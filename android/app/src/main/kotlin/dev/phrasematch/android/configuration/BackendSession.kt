package dev.phrasematch.android.configuration

import dev.phrasematch.android.network.PhraseMatchClient
import dev.phrasematch.android.persistence.CardStore
import java.util.UUID
import kotlinx.coroutines.CoroutineScope

/** Everything the app currently runs against one backend: its identity, its
 *  validated endpoint, the client and card store scoped to it, and the
 *  cancellable scope that owns every operation in flight for it.
 *
 *  A fresh session is created for each backend replacement — new [id], fresh
 *  [scope] — and replacing a session cancels the previous scope, so an
 *  abandoned lookup stops consuming a provider slot and no operation outlives
 *  the backend it was started against. Target-only settings changes never
 *  touch a session: [id] and [scope] survive them, and so does everything
 *  those operations are doing. */
data class BackendSession(
    val id: UUID,
    val endpoint: BackendEndpoint,
    val client: PhraseMatchClient,
    val store: CardStore,
    val scope: CoroutineScope,
)
