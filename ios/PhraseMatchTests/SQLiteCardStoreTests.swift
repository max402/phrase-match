import Foundation
import PhraseMatchCore
import SQLite3
import Testing

@testable import PhraseMatch

/// The device's offline memory, tested through the file rather than through a
/// fake: what a relaunch finds, what one backend's scope cannot see in
/// another's, and what a completion that fails halfway leaves behind.
///
/// Every test gets its own database file in its own temporary container, and the
/// store under test opens it the way the app does — through `DatabaseLocation` —
/// so the paths checked here are the paths the app reads.
@Suite("SQLiteCardStore")
struct SQLiteCardStoreTests {
    // MARK: - AC1: reopening the database

    /// A cache and a history list are worth having only if they survive the app
    /// being terminated, so the first session's store is released before the
    /// second one opens the same file.
    @Test("Reopening the database preserves the card and the ordered device history")
    func reopeningPreservesCachedCardAndSubmissionOrder() async throws {
        try await withDatabaseURL { url in
            let cardID = UUID()
            // Both snapshots carry a microsecond `updatedAt`, the precision at
            // which a lookup backend stamps and stores a generated card, and both
            // submissions are stamped partway through a second, as the device's
            // own clock does. Fixtures that stopped at the millisecond would let a
            // store that cut each timestamp to the millisecond pass this test.
            let draft = cardEnvelope(id: cardID, revision: 7, sourcePhrase: "ЁЖ",
                                     meaning: "Значение первой версии.")
            let corrected = cardEnvelope(id: cardID, revision: 8, sourcePhrase: "ЁЖ",
                                         meaning: "Значение после правки.")
            // The device clock moves backward between submissions.
            let draftCompletedAt = microInstant(1, 999_999)
            let correctedCompletedAt = microInstant(0, 500_000)

            try await withStore(at: url) { store in
                try await store.recordCompletion(card: draft, submittedPhrase: "ЁЖ",
                                                 completedAt: draftCompletedAt)
                try await store.recordCompletion(card: corrected, submittedPhrase: "е\u{0308}ж",
                                                 completedAt: correctedCompletedAt)
            }

            // The session's store is gone, so the file stands on its own: a
            // plain SQLite connection reads the corrected revision straight out
            // of the table, which says the data is the file's and not this
            // process's.
            let raw = try RawConnection(url: url)
            let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
            let fileSize = (attributes[.size] as? Int) ?? 0
            #expect(fileSize > 0, "the database file is empty")
            let storedRevision = try raw.int64("SELECT revision FROM cards;")
            #expect(storedRevision == 8, "the file holds the corrected card")

            // Nothing of the session is still attached to it, either. SQLite
            // lets a connection change the journal mode only while it is the one
            // connection on the file, so a store that kept its connection open —
            // or a prepared statement that outlived it, which is exactly what
            // holds a `sqlite3_close_v2` waiting — answers "database is locked"
            // here instead. The mode is set back to write-ahead logging first, so
            // the store below reopens the kind of file it wrote.
            let journalMode = try raw.text("PRAGMA journal_mode=DELETE;")
            #expect(journalMode == "delete", "another connection still had the file open")
            try raw.run("PRAGMA journal_mode=WAL;")

            let reopened = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let byID = try await reopened.card(id: cardID)
            #expect(byID == corrected, "the newest cached snapshot must be the one reopened")
            // The envelope comparison above already covers the timestamp; this
            // one names where the precision would be lost, because the cache
            // re-encodes the envelope into its own column rather than storing
            // the bytes it received.
            #expect(byID?.updatedAt == corrected.updatedAt,
                    "the cached updatedAt must survive to the microsecond it arrived at")
            let byPhrase = try await reopened.card(phrase: " ёж ")
            #expect(byPhrase == corrected, "a normalized lookup must find the reopened snapshot")

            let history = try await reopened.deviceHistory()
            #expect(history.count == 2, "two submissions, two rows")
            #expect(history.map(\.cardID) == [cardID, cardID])
            #expect(history.map(\.completedAt) == [draftCompletedAt, correctedCompletedAt],
                    "a reopened row keeps the completion instant exactly, part-second included")
            #expect(history[0].phrase.utf8.elementsEqual("ЁЖ".utf8),
                    "the first row keeps the first submitted spelling")
            #expect(history[1].phrase.utf8.elementsEqual("е\u{0308}ж".utf8),
                    "the second row keeps the second submitted spelling")
            #expect(history[0].id != history[1].id, "one row per submission")
        }
    }

    // MARK: - AC2: equivalent phrases, one scope

    @Test("Equivalent phrases find the same snapshot inside one backend partition")
    func equivalentPhrasesFindOneSnapshotInOneScope() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let cached = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ")
                try await store.upsert(cached)

                // The same cache slot, addressed every way a writer can spell it.
                // A combining mark composes into the letter before any spacing
                // is looked at, so `е\u{0308}Ж` is the same key as `ЁЖ` — while
                // `е\u{0308}\u{00a0}Ж`, with a space between the two letters, is
                // a different phrase and finds nothing.
                for spelling in ["ёж", "ЁЖ", " ЁЖ ", "\u{00a0}е\u{0308}ж\u{00a0}", "е\u{0308}Ж"] {
                    let found = try await store.card(phrase: spelling)
                    #expect(found == cached, "nothing cached for \(Array(spelling.unicodeScalars))")
                }
                let byID = try await store.card(id: cardID)
                #expect(byID == cached)
                let otherPhrase = try await store.card(phrase: "всё")
                #expect(otherPhrase == nil, "another phrase must not resolve to this snapshot")
                let spacedApart = try await store.card(phrase: "е\u{0308}\u{00a0}Ж")
                #expect(spacedApart == nil, "a space between the letters is another phrase")

                // The unique index makes the phrase slot exactly one row, so a
                // newer card for the same slot replaces the one it displaced
                // rather than crowding beside it.
                let replacement = cardEnvelope(id: UUID(), revision: 3, sourcePhrase: "е\u{0308}ж")
                try await store.upsert(replacement)
                let afterReplacement = try await store.card(phrase: "ЁЖ")
                #expect(afterReplacement == replacement)
                let displaced = try await store.card(id: cardID)
                #expect(displaced == nil, "the displaced snapshot is gone, not shadowed")

                let raw = try RawConnection(url: url)
                let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(cardRows == 1, "one slot, one row")
            }
        }
    }

    /// ADR 0001 item 8: cards and history are scoped by backend key, so two
    /// stores over one file are two independent views. Switching the base URL
    /// switches both collections at once and nothing leaks between them.
    @Test("One backend scope cannot read another scope's cards or history")
    func backendScopesStaySeparateInOneFile() async throws {
        try await withDatabaseURL { url in
            // One card id in both scopes on purpose: the primary key is the scope
            // plus the id, so the same card from two backends stays two rows.
            let sharedID = UUID()
            let pilotCard = cardEnvelope(id: sharedID, revision: 1, sourcePhrase: "ЁЖ",
                                         meaning: "Пилот.")
            let betaCard = cardEnvelope(id: sharedID, revision: 9, sourcePhrase: "е\u{0308}ж",
                                        meaning: "Пилот-бета.")

            let pilot = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let beta = try SQLiteCardStore(databaseURL: url, backendKey: betaBackend)

            try await pilot.upsert(pilotCard)
            try await beta.upsert(betaCard)
            try await pilot.recordCompletion(card: pilotCard, submittedPhrase: "ЁЖ",
                                             completedAt: instant(0))
            try await beta.recordCompletion(card: betaCard, submittedPhrase: " ЁЖ ",
                                            completedAt: instant(1))

            let inPilot = try await pilot.card(phrase: "ёж")
            #expect(inPilot == pilotCard, "the pilot scope answers")
            let inBeta = try await beta.card(phrase: "ёж")
            #expect(inBeta == betaCard, "the beta scope answers")
            let pilotByID = try await pilot.card(id: sharedID)
            #expect(pilotByID == pilotCard)
            let betaByID = try await beta.card(id: sharedID)
            #expect(betaByID == betaCard)

            let pilotHistory = try await pilot.deviceHistory()
            let betaHistory = try await beta.deviceHistory()
            #expect(pilotHistory.count == 1, "one scope's list holds only its own submissions")
            #expect(betaHistory.count == 1)
            #expect(pilotHistory[0].phrase.utf8.elementsEqual("ЁЖ".utf8))
            #expect(betaHistory[0].phrase.utf8.elementsEqual(" ЁЖ ".utf8))

            let raw = try RawConnection(url: url)
            let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
            #expect(cardRows == 2, "the same card id is one row per scope")
            let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
            #expect(historyRows == 2)
        }
    }

    // MARK: - AC3: a completion is all of it or none of it

    /// A failure injected *inside* the completion transaction, after the device
    /// row was already written: the row has to disappear with the snapshot that
    /// never arrived, so the test reads both collections afterwards and the raw
    /// row counts too.
    @Test("A completion transaction that fails stores neither partial row")
    func failedCompletionStoresNeitherPartialRow() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let kept = cardEnvelope(id: UUID(), revision: 9,
                                        sourcePhrase: "делать из мухи слона")
                try await store.upsert(kept)

                // SQLite refuses every insert into `cards` while this trigger is
                // there; the device-history insert succeeds first, so the failure
                // lands with one half of the completion already written.
                let injected = try RawConnection(url: url)
                try injected.run("""
                    CREATE TRIGGER cards_refuse BEFORE INSERT ON cards
                        BEGIN SELECT RAISE(ABORT, 'injected snapshot failure'); END;
                    """)

                let arriving = cardEnvelope(id: UUID(), revision: 4, sourcePhrase: "всё")
                let failure = try await expectFailure {
                    try await store.recordCompletion(card: arriving, submittedPhrase: "всё",
                                                     completedAt: instant(2))
                }
                if case let .sql(_, _, message) = failure {
                    #expect(message.contains("injected snapshot failure"),
                            "SQLite's own reason should reach the caller: \(message)")
                }
                try injected.run("DROP TRIGGER cards_refuse;")

                let snapshot = try await store.card(phrase: "всё")
                #expect(snapshot == nil, "no snapshot stored")
                let snapshotByID = try await store.card(id: arriving.id)
                #expect(snapshotByID == nil, "no snapshot stored")
                let history = try await store.deviceHistory()
                #expect(history.isEmpty, "no history row left behind")
                let untouched = try await store.card(phrase: "делать из мухи слона")
                #expect(untouched == kept, "the earlier snapshot is untouched")

                let raw = try RawConnection(url: url)
                let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(cardRows == 1)
                let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
                #expect(historyRows == 0)

                // The rolled-back completion left the store usable: the same
                // submission works once the injected failure is gone.
                try await store.recordCompletion(card: arriving, submittedPhrase: "всё",
                                                 completedAt: instant(2))
                let afterRetry = try await store.card(phrase: "Всё")
                #expect(afterRetry == arriving)
                let historyAfterRetry = try await store.deviceHistory()
                #expect(historyAfterRetry.count == 1)
            }
        }
    }

    /// The same rollback through a failure a caller can really cause: a card id
    /// that already sits in this scope under a different source phrase — the
    /// contract forbids re-keying a card, so this only arrives from a bad
    /// caller — collides after the submission row was written.
    @Test("A refused snapshot write takes the submission row it already appended back with it")
    func refusedSnapshotWriteRollsBackTheAppendedRow() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let cached = cardEnvelope(id: cardID, revision: 5, sourcePhrase: "ёж")
                try await store.upsert(cached)

                let rekeyed = cardEnvelope(id: cardID, revision: 7, sourcePhrase: "всё")
                let failure = try await expectFailure {
                    try await store.recordCompletion(card: rekeyed, submittedPhrase: "всё",
                                                     completedAt: instant(3))
                }
                #expect(failure.isConstraintViolation, "SQLite refused a uniqueness rule")

                let snapshot = try await store.card(phrase: "всё")
                #expect(snapshot == nil, "no partial snapshot")
                let cachedStillThere = try await store.card(id: cardID)
                #expect(cachedStillThere == cached, "the cached card is intact")
                let history = try await store.deviceHistory()
                #expect(history.isEmpty, "the row appended before the failure is gone too")

                let raw = try RawConnection(url: url)
                let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
                #expect(historyRows == 0)
                let storedRevision = try raw.int64("SELECT revision FROM cards;")
                #expect(storedRevision == 5)
            }
        }
    }

    // MARK: - AC4: revisions

    /// The ticket's worked example: a late arrival of an older revision keeps the
    /// newer snapshot on screen offline, and the writer's submission is still in
    /// history — two decisions in one transaction, with the guard on one of them
    /// (ADR 0001 items 9 and 10).
    @Test("An older revision keeps the newer snapshot and still records the submission")
    func olderRevisionKeepsNewerSnapshotAndRecordsSubmission() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let newer = cardEnvelope(id: cardID, revision: 4, sourcePhrase: "ЁЖ",
                                         meaning: "Версия 4.")
                try await store.upsert(newer)

                let older = cardEnvelope(id: cardID, revision: 3, sourcePhrase: "е\u{0308}ж",
                                         meaning: "Версия 3, запоздалая.")
                try await store.recordCompletion(card: older, submittedPhrase: "ЁЖ",
                                                 completedAt: instant(4))

                let byPhrase = try await store.card(phrase: "ёж")
                #expect(byPhrase == newer, "revision 4 must still be the cached snapshot")
                let byID = try await store.card(id: cardID)
                #expect(byID == newer)
                let history = try await store.deviceHistory()
                #expect(history.count == 1,
                        "the submission is recorded even though the card did not change")
                #expect(history[0].phrase.utf8.elementsEqual("ЁЖ".utf8))
                #expect(history[0].cardID == cardID)

                // The same guard on the plain cache write.
                try await store.upsert(older)
                let afterUpsert = try await store.card(phrase: "ЁЖ")
                #expect(afterUpsert == newer)
                let afterUpsertByID = try await store.card(id: cardID)
                #expect(afterUpsertByID == newer)
            }
        }
    }

    /// "Same or a newer revision" means equal revisions do land — a refreshed copy
    /// of the revision the device already holds is still the newest word on the
    /// card — and that a newer revision always replaces.
    @Test("An equal revision replaces the snapshot and a newer one always wins")
    func equalAndNewerRevisionsReplaceTheSnapshot() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let first = cardEnvelope(id: cardID, revision: 4, sourcePhrase: "ЁЖ",
                                         meaning: "Первое значение.")
                try await store.upsert(first)

                let sameRevision = cardEnvelope(id: cardID, revision: 4, sourcePhrase: "е\u{0308}ж",
                                                meaning: "Та же ревизия, свежие данные.")
                try await store.upsert(sameRevision)
                let afterSame = try await store.card(phrase: "ЁЖ")
                #expect(afterSame == sameRevision, "an equal revision may replace the snapshot")

                let newer = cardEnvelope(id: cardID, revision: 5, sourcePhrase: "ЁЖ",
                                         meaning: "Версия 5.")
                try await store.upsert(newer)
                let afterNewer = try await store.card(phrase: "е\u{0308}ж")
                #expect(afterNewer == newer)

                let olderAgain = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ",
                                              meaning: "Запоздалая версия 2.")
                try await store.upsert(olderAgain)
                let afterOlderAgain = try await store.card(id: cardID)
                #expect(afterOlderAgain == newer, "the newest revision survives a late older one")

                let raw = try RawConnection(url: url)
                let storedRevision = try raw.int64("SELECT revision FROM cards;")
                #expect(storedRevision == 5)
            }
        }
    }

    // MARK: - Submitted spellings

    /// Repeats of the same phrase are separate lookups and separate rows, and
    /// each row shows what the writer typed. Swift's `==` calls `ЁЖ` and
    /// `е\u{0308}ж` the same string, so the rows are compared byte by byte.
    @Test("Two spellings of one phrase are two submissions and one cached card")
    func submittedSpellingsStaySeparateRows() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let first = cardEnvelope(id: cardID, revision: 1, sourcePhrase: "ЁЖ")
                // The backend keys the card by its stored source, so a second
                // lookup of the same card answers with the same source phrase;
                // only what the writer submitted differs. The ticket's example
                // pair is the first two rows: `ЁЖ` then `ёж`, one card.
                try await store.recordCompletion(card: first, submittedPhrase: "ЁЖ",
                                                 completedAt: instant(5))
                try await store.recordCompletion(card: first, submittedPhrase: "ёж",
                                                 completedAt: instant(6))
                let corrected = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ",
                                             meaning: "После правки.")
                try await store.recordCompletion(card: corrected, submittedPhrase: "е\u{0308}ж",
                                                 completedAt: instant(7))

                let raw = try RawConnection(url: url)
                let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(cardRows == 1, "one card, one cached snapshot")
                let cached = try await store.card(id: cardID)
                #expect(cached == corrected, "the newest revision is what the slot holds")
                let byNormalizedPhrase = try await store.card(phrase: "ЁЖ")
                #expect(byNormalizedPhrase == corrected, "the slot is found by the normalized key")

                let history = try await store.deviceHistory()
                #expect(history.count == 3, "three submissions, three rows")
                #expect(history.map(\.cardID) == [cardID, cardID, cardID])
                #expect(history[0].phrase.utf8.elementsEqual("ЁЖ".utf8))
                #expect(history[1].phrase.utf8.elementsEqual("ёж".utf8))
                #expect(history[2].phrase.utf8.elementsEqual("е\u{0308}ж".utf8))
                // Swift's `==` reads the decomposed and precomposed spellings as
                // the same string, so equality is not what separates these rows:
                // the bytes are, and they are what the store kept apart.
                #expect(history[1].phrase == history[2].phrase,
                        "Swift calls the two spellings the same phrase")
                #expect(!history[1].phrase.utf8.elementsEqual(history[2].phrase.utf8),
                        "the store kept the two spellings apart as bytes")
                #expect(!history[0].phrase.utf8.elementsEqual(history[1].phrase.utf8),
                        "the case pair is kept apart as bytes too")
                #expect(Set(history.map(\.id)).count == 3, "one row identity per submission")
            }
        }
    }

    // MARK: - Statements, WAL and the busy timeout

    /// Statements are prepared once and run again for every lookup, so a binding
    /// left behind by one run is a wrong answer on the next. Both slots are
    /// written and read on every round, and the two submissions in a round share
    /// one instant, so the order the list comes back in is the sequence column's
    /// doing rather than the timestamps'.
    @Test("Reused statements keep each run's bindings and order straight")
    func reusedStatementsKeepEachRunsBindings() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let firstID = UUID()
                let secondID = UUID()
                let rounds = 20
                var expectedSubmissions: [String] = []
                var expectedCardIDs: [UUID] = []
                var expectedInstants: [Date] = []

                for round in 1...rounds {
                    let first = cardEnvelope(id: firstID, revision: round, sourcePhrase: "ЁЖ",
                                             meaning: "Значение \(round).")
                    let second = cardEnvelope(id: secondID, revision: round,
                                              sourcePhrase: "делать из мухи слона",
                                              meaning: "Meaning \(round).")
                    try await store.recordCompletion(card: first,
                                                     submittedPhrase: "ЁЖ \(round)",
                                                     completedAt: instant(round))
                    try await store.recordCompletion(card: second,
                                                     submittedPhrase: "Делать из мухи слона \(round)",
                                                     completedAt: instant(round))
                    expectedSubmissions += ["ЁЖ \(round)", "Делать из мухи слона \(round)"]
                    expectedCardIDs += [firstID, secondID]
                    expectedInstants += [instant(round), instant(round)]

                    // Read both slots by phrase and by id after every write: a
                    // stale binding shows up as the wrong card, not as a crash.
                    let firstByPhrase = try await store.card(phrase: "ёж")
                    #expect(firstByPhrase == first, "round \(round): the ёж slot")
                    let firstByID = try await store.card(id: firstID)
                    #expect(firstByID == first, "round \(round): the ёж card id")
                    let secondByPhrase = try await store.card(
                        phrase: "\u{00a0}ДЕЛАТЬ из  мухи слона\u{00a0}")
                    #expect(secondByPhrase == second, "round \(round): the long slot")
                    let secondByID = try await store.card(id: secondID)
                    #expect(secondByID == second, "round \(round): the long card id")
                }

                let history = try await store.deviceHistory()
                #expect(history.count == rounds * 2)
                #expect(history.map(\.phrase) == expectedSubmissions,
                        "submissions come back in the order they happened")
                #expect(history.map(\.cardID) == expectedCardIDs)
                #expect(history.map(\.completedAt) == expectedInstants,
                        "equal instants do not scramble the order")

                // And nothing from those forty store calls is still running.
                // Truncating the write-ahead log is something SQLite refuses
                // while a reader is partway through it or a writer still holds a
                // transaction open — `checkpointNoticesAReadStillUsingTheLog`
                // shows the refusal — so an empty log here, with the store still
                // open, says every reused statement released its cursor and every
                // completion committed.
                let probe = try RawConnection(url: url)
                let checkpoint = try probe.checkpointAndTruncate()
                #expect(checkpoint == (busy: 0, log: 0, checkpointed: 0),
                        "a read cursor or an open transaction outlived a store call: \(checkpoint)")
            }
        }
    }

    /// The control for the checkpoint above: the same call on the same kind of
    /// file, with a read that is still using the log. Without this the empty
    /// result in the reuse test would prove nothing, because a log that was
    /// already empty truncates no matter what left it empty.
    @Test("A checkpoint notices a read that is still using the log")
    func checkpointNoticesAReadStillUsingTheLog() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                try await store.upsert(cardEnvelope(id: cardID, revision: 1, sourcePhrase: "ЁЖ"))

                let reader = try RawConnection(url: url)
                try reader.beginRead("SELECT card_id FROM cards;")

                // Pages the reader above has never seen: this is what the log
                // grows from, and it is why a checkpoint cannot truncate it yet.
                try await store.upsert(cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ"))

                let probe = try RawConnection(url: url)
                let blocked = try probe.checkpointAndTruncate()
                #expect(blocked.busy != 0 || blocked.log > 0,
                        "a reader still on the old snapshot did not stop the truncation: \(blocked)")

                try reader.endRead()
                let cleared = try probe.checkpointAndTruncate()
                #expect(cleared == (busy: 0, log: 0, checkpointed: 0),
                        "the log still held pages after the reader left: \(cleared)")
            }
        }
    }

    @Test("The store opens the file in WAL with a bounded busy timeout")
    func storeOpensInWALWithBoundedBusyTimeout() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let settings = try await store.storageSettings
                #expect(settings.journalMode == "wal",
                        "a reader must not block a completion that is committing")
                #expect(settings.busyTimeoutMilliseconds == SQLiteConnection.busyTimeoutMilliseconds,
                        "the timeout the store asks for is the one its connection has")
                #expect(settings.busyTimeoutMilliseconds > 0,
                        "zero would fail at once instead of waiting for a co-writer")
                #expect(settings.busyTimeoutMilliseconds <= 5_000,
                        "the wait for another writer has to be bounded")
            }
            // Journal mode is a property of the file, so a plain connection on
            // the same path sees the same thing.
            let raw = try RawConnection(url: url)
            let journalMode = try raw.text("PRAGMA journal_mode;")
            #expect(journalMode == "wal")
        }
    }

    // MARK: - Schema initialization

    @Test("A fresh install reaches schema version 1 and reopening runs no further step")
    func freshInstallReachesVersionOne() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                try await store.upsert(cardEnvelope(id: UUID(), revision: 3, sourcePhrase: "ЁЖ"))
                try await store.recordCompletion(card: cardEnvelope(id: UUID(), revision: 1,
                                                                    sourcePhrase: "всё"),
                                                 submittedPhrase: "всё", completedAt: instant(0))
            }

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 1, "a fresh install is at the version this build knows")
            let tables = try raw.int64("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table';")
            #expect(tables == 2, "cards and device_history")

            // The version is already current, so the second open runs no DDL at
            // all and finds both collections exactly as they were left.
            try await withStore(at: url) { store in
                let cached = try await store.card(phrase: "е\u{0308}ж")
                #expect(cached != nil)
                let history = try await store.deviceHistory()
                #expect(history.count == 1)
                let settings = try await store.storageSettings
                #expect(settings.journalMode == "wal")
            }
            let versionAfterReopen = try raw.int64("PRAGMA user_version;")
            #expect(versionAfterReopen == 1)
            let tablesAfterReopen = try raw.int64(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table';")
            #expect(tablesAfterReopen == 2)
        }
    }

    /// Creating the tables, checking that they are the tables the store's own
    /// statements read, and recording the version are one transaction. A schema
    /// this build cannot use therefore leaves no version bump and no half-built
    /// schema behind, so a later launch can still try.
    @Test("A schema this build cannot read rolls the version bump back")
    func unreadableSchemaRollsBackTheVersionBump() async throws {
        try await withDatabaseURL { url in
            let blocking = try RawConnection(url: url)
            try blocking.run("CREATE TABLE cards (nonsense INTEGER);")

            let failure = try await expectFailure {
                _ = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            }
            #expect(failure.description.contains("normalized_phrase"),
                    "the failure should name what is missing: \(failure.description)")

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 0, "the bump to version 1 rolled back with the step")
            let historyTable = try raw.int64(
                "SELECT COUNT(*) FROM sqlite_master WHERE name = 'device_history';")
            #expect(historyTable == 0, "the table this step did create rolled back with it")

            // And the file is still openable by a build that knows the schema:
            // with the impostor table gone, the same step applies cleanly.
            try blocking.run("DROP TABLE cards;")
            try await withStore(at: url) { store in
                let history = try await store.deviceHistory()
                #expect(history.isEmpty)
            }
            let versionAfterRepair = try raw.int64("PRAGMA user_version;")
            #expect(versionAfterRepair == 1)
        }
    }

    /// A database written by a newer build is refused rather than quietly
    /// downgraded, and it is left exactly as it was found.
    @Test("A database from a newer build is refused and left alone")
    func newerSchemaVersionIsRefusedAndLeftAlone() async throws {
        try await withDatabaseURL { url in
            let future = try RawConnection(url: url)
            try future.run("PRAGMA user_version = 99;")

            _ = try await expectFailure {
                _ = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            }

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 99, "the refusal changed nothing")
            let objects = try raw.int64("SELECT COUNT(*) FROM sqlite_master;")
            #expect(objects == 0, "nothing was created in a file this build refused")
        }
    }

    // MARK: - Where the file goes

    @Test("One container always resolves to the same database file")
    func locationIsStableForAContainer() throws {
        let container = newContainer()
        let resolved = try DatabaseLocation.databaseURL(containerURL: container)
        let again = try DatabaseLocation.databaseURL(containerURL: container)
        #expect(resolved == again, "the same container must resolve to the same file next launch")
        #expect(resolved.lastPathComponent == DatabaseLocation.databaseFileName)

        // A trailing slash or a "." step names the same directory, so it must not
        // move the cache to a new file.
        let spelledDifferently = URL(fileURLWithPath: "\(container.path)/./")
        let resolvedAgain = try DatabaseLocation.databaseURL(containerURL: spelledDifferently)
        #expect(resolved == resolvedAgain, "the same directory in another spelling")

        // A different container is a different database.
        let elsewhere = try DatabaseLocation.databaseURL(containerURL: newContainer())
        #expect(resolved != elsewhere)

        // Something that is not a path on disk cannot hold it.
        #expect(throws: CardStoreFailure.self) {
            _ = try DatabaseLocation.databaseURL(containerURL: URL(string: "https://pilot.example.org")!)
        }
    }

    /// The first launch into a container the system has not created yet still
    /// gets a working database.
    @Test("Opening a database whose container does not exist yet creates it")
    func openingCreatesAMissingContainer() async throws {
        let root = newContainer()
        let container = root.appending(path: "Support")
        let url = try DatabaseLocation.databaseURL(containerURL: container)
        #expect(!FileManager.default.fileExists(atPath: container.path))
        defer { try? FileManager.default.removeItem(at: root) }

        try await withStore(at: url) { store in
            try await store.upsert(cardEnvelope(id: UUID(), revision: 1, sourcePhrase: "ЁЖ"))
            #expect(FileManager.default.fileExists(atPath: container.path),
                    "the container was created on the way to the file")
            #expect(FileManager.default.fileExists(atPath: url.path))
        }
    }

    /// The view models in later tickets hold a `CardStore`, not a
    /// `SQLiteCardStore`, so the protocol has to carry everything this ticket
    /// promises — including through an actor behind the existential.
    @Test("The store is usable through the CardStore protocol")
    func usableThroughTheCardStoreProtocol() async throws {
        try await withDatabaseURL { url in
            let store: CardStore = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let cached = cardEnvelope(id: UUID(), revision: 1, sourcePhrase: "ЁЖ")

            try await store.upsert(cached)
            try await store.recordCompletion(card: cached, submittedPhrase: " ЁЖ ",
                                             completedAt: instant(0))

            let byPhrase = try await store.card(phrase: "ёж")
            #expect(byPhrase == cached)
            let byID = try await store.card(id: cached.id)
            #expect(byID == cached)
            let miss = try await store.card(phrase: "всё")
            #expect(miss == nil)
            let history = try await store.deviceHistory()
            #expect(history.count == 1)
            #expect(history[0].phrase.utf8.elementsEqual(" ЁЖ ".utf8))
            #expect(history[0].completedAt == instant(0))
        }
    }
}

// MARK: - Test scaffolding

/// The two scopes these tests use: one host, and the same host with a base path,
/// which ADR 0001 says are different backends.
private let pilotBackend = "https://pilot.example.org"
private let betaBackend = "https://pilot.example.org/pilot-b"

/// A card in the contract shape, with a timestamp derived from its revision.
///
/// The timestamp is microsecond-precise rather than a whole second on purpose:
/// a lookup backend stamps a generated card with its system clock and stores it
/// at microsecond precision, so this is the shape of `updatedAt` a real lookup
/// hands the cache — and a cache that quietly kept only milliseconds fails the
/// envelope comparisons here instead of passing them.
private func cardEnvelope(id: UUID, revision: Int, sourcePhrase: String,
                          meaning: String = "Значение по умолчанию.") -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: revision,
        updatedAt: microInstant(revision, 123_456),
        provenance: CardProvenance(origin: .generated, provider: "flash",
                                   model: "Flash Next", promptVersion: "v1"),
        content: CardContent(
            source: CardSource(phrase: sourcePhrase, language: "ru"),
            meaning: meaning,
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "die Affen steif machen",
                                                  register: "umgangssprachlich",
                                                  closenessNote: "nah dran",
                                                  example: "Beispiel.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: [CardVariant(phrase: "make a big fuss",
                                                  register: "informal",
                                                  closenessNote: "close",
                                                  example: "Example.")],
                           warnings: [CardWarning(phrase: "make an elephant out of a flea",
                                                  note: "Literal, but not idiomatic.")]),
            ],
            usageNotes: ["Used about small problems made large."],
            origin: CardOrigin(status: "imagery", note: "From the image of a flea made large.")))
}

/// An instant a whole number of seconds after the epoch.
///
/// For the places a test wants an exact second — usually so that two submissions
/// share one instant and the `sequence` column is what separates them. Anywhere
/// a timestamp is one a clock really produced, use `microInstant(_:_:)`.
private func instant(_ offset: Int) -> Date {
    Date(timeIntervalSince1970: 1_770_000_000 + Double(offset))
}

/// The instant `offset` whole seconds and `microseconds` microseconds after the
/// epoch — the precision a clock actually produces.
///
/// A lookup backend stamps a generated card with its system clock and truncates
/// to microseconds before storing it, and the device stamps a completion
/// partway through a second, so neither a card's `updatedAt` nor a row's
/// `completedAt` lands on a millisecond boundary in real use. Keeping that in
/// the fixtures is what makes a store that lost the fraction fail here.
private func microInstant(_ offset: Int, _ microseconds: Int) -> Date {
    Date(timeIntervalSince1970:
            1_770_000_000 + Double(offset) + Double(microseconds) / 1_000_000)
}

/// A fresh container for one test's database.
private func newContainer() -> URL {
    FileManager.default.temporaryDirectory
        .appendingPathComponent("card-store-\(UUID().uuidString)", isDirectory: true)
}

/// Runs `body` against a database URL in a container created for this test and
/// deleted afterwards, so no two tests share a file and no test leaves one.
private func withDatabaseURL(_ body: (URL) async throws -> Void) async throws {
    let container = newContainer()
    defer { try? FileManager.default.removeItem(at: container) }
    try await body(try DatabaseLocation.databaseURL(containerURL: container))
}

/// Opens a store on `url` for `body`; the store is released when `body` returns.
private func withStore(at url: URL, backendKey: String = pilotBackend,
                       _ body: (SQLiteCardStore) async throws -> Void) async throws {
    try await body(try SQLiteCardStore(databaseURL: url, backendKey: backendKey))
}

/// Runs `body`, expecting it to fail, and hands the failure back to inspect. A
/// call that succeeds — or throws something else — fails the test here rather
/// than at the next assertion.
private func expectFailure(_ body: () async throws -> Void) async throws -> CardStoreFailure {
    var thrown: CardStoreFailure?
    do {
        try await body()
    } catch let failure as CardStoreFailure {
        thrown = failure
    } catch {
        Issue.record("expected a CardStoreFailure, got \(error)")
    }
    return try #require(thrown, "expected the call to fail and it returned normally")
}

/// A plain second connection to the same file, for reading what SQLite really
/// holds, for causing a failure no store call can cause, and for holding a read
/// open so that a checkpoint has something to notice.
private final class RawConnection {
    private let handle: OpaquePointer
    private var readCursor: OpaquePointer?

    /// Opens the file directly, creating a container the store has not made yet
    /// so a test can set a file up before the first store ever opens it.
    init(url: URL) throws {
        let directory = url.deletingLastPathComponent()
        if !FileManager.default.fileExists(atPath: directory.path) {
            try FileManager.default.createDirectory(at: directory,
                                                    withIntermediateDirectories: true)
        }
        var opened: OpaquePointer?
        let result = url.path.withCString { path in
            sqlite3_open_v2(path, &opened, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil)
        }
        guard result == SQLITE_OK, let opened else {
            if let opened { sqlite3_close_v2(opened) }
            throw CardStoreFailure.sql(operation: "test helper open \(url.path)",
                                       result: result, message: "could not open the test database")
        }
        self.handle = opened
    }

    deinit {
        if let readCursor { sqlite3_finalize(readCursor) }
        sqlite3_close(handle)
    }

    /// Runs one statement, stepping over any rows it returns. Autocommit, so it
    /// is committed the moment it finishes and the next connection sees it.
    func run(_ sql: String) throws {
        let statement = try prepare(sql)
        defer { sqlite3_finalize(statement) }
        var result = sqlite3_step(statement)
        while result == SQLITE_ROW { result = sqlite3_step(statement) }
        guard result == SQLITE_DONE else { throw failure("run \(sql)", result) }
    }

    /// The first column of the first row, as an integer.
    func int64(_ sql: String) throws -> Int64 {
        let statement = try prepare(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { throw failure(sql, SQLITE_DONE) }
        return sqlite3_column_int64(statement, 0)
    }

    /// The first column of the first row, as text.
    func text(_ sql: String) throws -> String {
        let statement = try prepare(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { throw failure(sql, SQLITE_DONE) }
        guard let text = sqlite3_column_text(statement, 0) else { throw failure(sql, SQLITE_ERROR) }
        return String(cString: text)
    }

    /// Checkpoints the write-ahead log and truncates it, answering with SQLite's
    /// own three numbers: how busy it was, how many pages the log held and how
    /// many of them it copied. SQLite will not truncate a log another connection
    /// is still reading or still has a transaction open on, so `(0, 0, 0)` says
    /// both that everything that was written is committed and that no reader is
    /// still standing in the way. A checkpoint SQLite refuses outright, instead
    /// of reporting as busy, throws.
    func checkpointAndTruncate() throws -> (busy: Int, log: Int, checkpointed: Int) {
        let statement = try prepare("PRAGMA wal_checkpoint(TRUNCATE);")
        defer { sqlite3_finalize(statement) }
        let result = sqlite3_step(statement)
        guard result == SQLITE_ROW else { throw failure("wal_checkpoint(TRUNCATE)", result) }
        return (busy: Int(sqlite3_column_int64(statement, 0)),
                log: Int(sqlite3_column_int64(statement, 1)),
                checkpointed: Int(sqlite3_column_int64(statement, 2)))
    }

    /// Starts a read transaction and leaves its cursor on the first row, which
    /// is what keeps this connection looking at an older copy of the database.
    /// `endRead` lets go of it.
    func beginRead(_ sql: String) throws {
        try run("BEGIN;")
        let statement = try prepare(sql)
        guard sqlite3_step(statement) == SQLITE_ROW else {
            sqlite3_finalize(statement)
            try run("COMMIT;")
            throw failure("begin read \(sql)", SQLITE_DONE)
        }
        readCursor = statement
    }

    /// Releases the cursor `beginRead` left open and commits the read.
    func endRead() throws {
        if let readCursor { sqlite3_finalize(readCursor) }
        readCursor = nil
        try run("COMMIT;")
    }

    private func prepare(_ sql: String) throws -> OpaquePointer {
        var statement: OpaquePointer?
        let result = sql.withCString { text in sqlite3_prepare_v2(handle, text, -1, &statement, nil) }
        if result != SQLITE_OK {
            if let statement { sqlite3_finalize(statement) }
            throw failure("prepare \(sql)", result)
        }
        guard let statement else { throw failure("prepare \(sql)", SQLITE_ERROR) }
        return statement
    }

    private func failure(_ operation: String, _ result: Int32) -> CardStoreFailure {
        CardStoreFailure.sql(operation: "test helper \(operation)", result: result,
                             message: sqlite3_errmsg(handle).map { String(cString: $0) } ?? "")
    }
}
