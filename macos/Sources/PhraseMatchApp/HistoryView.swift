import AppKit
import PhraseMatchCore

/// The history surface: a page of completed submissions (newest first,
/// repeats included) that the writer can page through with **Load more**,
/// and a card page that reopens the selected item's *current* card through
/// the T-012 result view (T-013).
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). The view
/// only mirrors `HistoryViewModel` state: row clicks call
/// `select(cardID:)`, **Load more** calls `loadMore()`, and the Retry
/// controls call `retry()`. Each row shows the submitted phrase — kept as
/// submitted (plan §3) — and the lookup time formatted in the local locale
/// and time zone.
///
/// Two pages share the surface: the list page, and the card page shown
/// while a selection is loading, loaded, or failed. The card page can step
/// back to the list; the header's **Back** control returns to the lookup
/// via `onReturnToLookup`, routed by `RootView`.
@MainActor
final class HistoryView: NSView {
    /// Called by the header's Back control: `RootView` switches the panel
    /// back to the lookup page. Assigned by `RootView` right after its own
    /// `super.init`, because a closure capturing `self` cannot be formed
    /// before that call.
    var onReturnToLookup: (@MainActor () -> Void)?

    /// Called after every render so `RootView` can re-fit the panel, the
    /// same contract as the lookup result surface.
    var onResize: (@MainActor () -> Void)?

    private let historyViewModel: HistoryViewModel

    /// The rows currently rendered, indexed by the row's view tag; a row
    /// click resolves the selection's card ID from here.
    private var renderedItems: [HistoryItem] = []

    /// Localized date-and-time formatting for the row timestamps (plan §3:
    /// the stored UTC instant is displayed in the writer's locale).
    private let dateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        return formatter
    }()

    // MARK: - Header

    /// Returns to the lookup page (the task's "return path to lookup").
    private let backButton: NSButton = {
        let button = NSButton(title: "← Back", target: nil, action: nil)
        button.bezelStyle = .inline
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    private let titleLabel: NSTextField = {
        let label = NSTextField(labelWithString: "History")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    // MARK: - List page

    private let listContainer: NSView = {
        let view = NSView()
        view.translatesAutoresizingMaskIntoConstraints = false
        return view
    }()

    /// The list's scrollable viewport; the row stack is its document view,
    /// laid out by constraints and capped like the result viewport.
    private let listScrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    private let rowStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 8
        stack.edgeInsets = NSEdgeInsets(top: 4, left: 0, bottom: 4, right: 0)
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    private var listViewportHeight: NSLayoutConstraint!

    /// Shown when the refreshed history contains no submissions.
    private let emptyLabel: NSTextField = {
        let label = NSTextField(labelWithString: "No lookups yet.")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Shown while the first page is being (re)loaded.
    private let loadingLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Loading…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The failure message for a failed page or an empty failed refresh.
    private let errorLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Retries the failed operation (first page or next page).
    private let retryButton: NSButton = {
        let button = NSButton(title: "Retry", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// Pages past the loaded rows with the `nextBefore` cursor; hidden at
    /// the end of history and while a page is in flight.
    private let loadMoreButton: NSButton = {
        let button = NSButton(title: "Load more", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    // MARK: - Card page

    private let cardContainer: NSView = {
        let view = NSView()
        view.isHidden = true
        view.translatesAutoresizingMaskIntoConstraints = false
        return view
    }()

    /// Steps back from the card to the list without leaving the history.
    private let cardBackButton: NSButton = {
        let button = NSButton(title: "← History list", target: nil, action: nil)
        button.bezelStyle = .inline
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// The selected item's submitted phrase and lookup time, above the
    /// reopened card.
    private let cardHeaderLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .semibold)
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    private let cardLoadingLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Loading…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The card-fetch failure message (the list stays behind the card page).
    private let cardErrorLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Re-fetches the selected item's card.
    private let cardRetryButton: NSButton = {
        let button = NSButton(title: "Retry", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// The reopened card, rendered by the T-012 result view.
    let resultCardView = ResultCardView()

    private let cardScrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    private var cardViewportHeight: NSLayoutConstraint!

    /// The card ID the card page currently displays (or is loading), so
    /// the card page's Retry re-selects the same item.
    private var displayedCardID: UUID?

    // MARK: - Init

    init(historyViewModel: HistoryViewModel) {
        self.historyViewModel = historyViewModel
        super.init(frame: NSRect(x: 0, y: 0, width: 328, height: 200))
        translatesAutoresizingMaskIntoConstraints = false

        backButton.target = self
        backButton.action = #selector(backTapped)
        retryButton.target = self
        retryButton.action = #selector(retryTapped)
        loadMoreButton.target = self
        loadMoreButton.action = #selector(loadMoreTapped)
        cardBackButton.target = self
        cardBackButton.action = #selector(cardBackTapped)
        cardRetryButton.target = self
        cardRetryButton.action = #selector(cardRetryTapped)

        cardScrollView.documentView = resultCardView
        listScrollView.documentView = rowStack
        listViewportHeight = listScrollView.heightAnchor.constraint(equalToConstant: 0)
        listViewportHeight.priority = .defaultHigh
        cardViewportHeight = cardScrollView.heightAnchor.constraint(equalToConstant: 0)
        cardViewportHeight.priority = .defaultHigh

        addSubview(backButton)
        addSubview(titleLabel)
        addSubview(listContainer)
        listContainer.addSubview(listScrollView)
        listContainer.addSubview(emptyLabel)
        listContainer.addSubview(loadingLabel)
        listContainer.addSubview(errorLabel)
        listContainer.addSubview(retryButton)
        listContainer.addSubview(loadMoreButton)
        addSubview(cardContainer)
        cardContainer.addSubview(cardBackButton)
        cardContainer.addSubview(cardHeaderLabel)
        cardContainer.addSubview(cardLoadingLabel)
        cardContainer.addSubview(cardErrorLabel)
        cardContainer.addSubview(cardRetryButton)
        cardContainer.addSubview(cardScrollView)

        // Bound the wrapped labels at the panel's content width, like the
        // lookup result surface, so long phrases and card text wrap instead
        // of inflating the panel past its fixed width.
        let listWidth = rowStack.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        listWidth.priority = .defaultHigh
        let cardWidth = resultCardView.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        cardWidth.priority = .defaultHigh
        let headerWidth = cardHeaderLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        headerWidth.priority = .defaultHigh

        NSLayoutConstraint.activate([
            backButton.leadingAnchor.constraint(equalTo: leadingAnchor),
            backButton.topAnchor.constraint(equalTo: topAnchor),
            titleLabel.leadingAnchor.constraint(equalTo: backButton.trailingAnchor, constant: 8),
            titleLabel.centerYAnchor.constraint(equalTo: backButton.centerYAnchor),

            listContainer.leadingAnchor.constraint(equalTo: leadingAnchor),
            listContainer.trailingAnchor.constraint(equalTo: trailingAnchor),
            listContainer.topAnchor.constraint(equalTo: backButton.bottomAnchor, constant: 8),
            listContainer.bottomAnchor.constraint(equalTo: bottomAnchor),

            listScrollView.leadingAnchor.constraint(equalTo: listContainer.leadingAnchor),
            listScrollView.trailingAnchor.constraint(equalTo: listContainer.trailingAnchor),
            listScrollView.topAnchor.constraint(equalTo: listContainer.topAnchor),
            listViewportHeight,
            rowStack.leadingAnchor.constraint(equalTo: listScrollView.contentView.leadingAnchor),
            rowStack.trailingAnchor.constraint(equalTo: listScrollView.contentView.trailingAnchor),
            rowStack.topAnchor.constraint(equalTo: listScrollView.contentView.topAnchor),
            listWidth,

            emptyLabel.leadingAnchor.constraint(equalTo: listContainer.leadingAnchor),
            emptyLabel.topAnchor.constraint(equalTo: listContainer.topAnchor, constant: 4),
            emptyLabel.trailingAnchor.constraint(lessThanOrEqualTo: listContainer.trailingAnchor),

            loadingLabel.leadingAnchor.constraint(equalTo: emptyLabel.leadingAnchor),
            loadingLabel.topAnchor.constraint(equalTo: emptyLabel.bottomAnchor, constant: 4),

            errorLabel.leadingAnchor.constraint(equalTo: emptyLabel.leadingAnchor),
            errorLabel.topAnchor.constraint(equalTo: loadingLabel.bottomAnchor, constant: 4),
            errorLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: listContainer.trailingAnchor
            ),

            retryButton.leadingAnchor.constraint(equalTo: emptyLabel.leadingAnchor),
            retryButton.topAnchor.constraint(equalTo: errorLabel.bottomAnchor, constant: 6),

            loadMoreButton.leadingAnchor.constraint(equalTo: emptyLabel.leadingAnchor),
            loadMoreButton.topAnchor.constraint(equalTo: retryButton.bottomAnchor, constant: 8),
            loadMoreButton.bottomAnchor.constraint(
                lessThanOrEqualTo: listContainer.bottomAnchor
            ),

            cardContainer.leadingAnchor.constraint(equalTo: leadingAnchor),
            cardContainer.trailingAnchor.constraint(equalTo: trailingAnchor),
            cardContainer.topAnchor.constraint(equalTo: backButton.bottomAnchor, constant: 8),
            cardContainer.bottomAnchor.constraint(equalTo: bottomAnchor),

            cardBackButton.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardBackButton.topAnchor.constraint(equalTo: cardContainer.topAnchor),

            cardHeaderLabel.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardHeaderLabel.topAnchor.constraint(equalTo: cardBackButton.bottomAnchor, constant: 8),
            cardHeaderLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: cardContainer.trailingAnchor
            ),

            cardLoadingLabel.leadingAnchor.constraint(equalTo: cardHeaderLabel.leadingAnchor),
            cardLoadingLabel.topAnchor.constraint(equalTo: cardHeaderLabel.bottomAnchor, constant: 4),

            cardErrorLabel.leadingAnchor.constraint(equalTo: cardHeaderLabel.leadingAnchor),
            cardErrorLabel.topAnchor.constraint(equalTo: cardLoadingLabel.bottomAnchor, constant: 4),
            cardErrorLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: cardContainer.trailingAnchor
            ),

            cardRetryButton.leadingAnchor.constraint(equalTo: cardHeaderLabel.leadingAnchor),
            cardRetryButton.topAnchor.constraint(equalTo: cardErrorLabel.bottomAnchor, constant: 6),

            resultCardView.topAnchor.constraint(equalTo: cardScrollView.contentView.topAnchor),
            resultCardView.leadingAnchor.constraint(equalTo: cardScrollView.contentView.leadingAnchor),
            resultCardView.trailingAnchor.constraint(equalTo: cardScrollView.contentView.trailingAnchor),

            cardScrollView.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardScrollView.trailingAnchor.constraint(equalTo: cardContainer.trailingAnchor),
            cardScrollView.topAnchor.constraint(
                equalTo: cardHeaderLabel.bottomAnchor, constant: 8
            ),
            cardViewportHeight,
            cardScrollView.bottomAnchor.constraint(
                lessThanOrEqualTo: cardContainer.bottomAnchor
            ),
        ])

        historyViewModel.onListStateChange = { [weak self] state in
            MainActor.assumeIsolated {
                self?.renderList(state)
            }
        }
        historyViewModel.onCardStateChange = { [weak self] state in
            MainActor.assumeIsolated {
                self?.renderCard(state)
            }
        }
        renderList(historyViewModel.listState)
        renderCard(historyViewModel.cardState)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Actions

    @objc private func backTapped() {
        onReturnToLookup?()
    }

    @objc private func cardBackTapped() {
        historyViewModel.clearSelection()
        showListPage()
    }

    @objc private func retryTapped() {
        historyViewModel.retry()
    }

    @objc private func loadMoreTapped() {
        historyViewModel.loadMore()
    }

    @objc private func cardRetryTapped() {
        if let displayedCardID {
            historyViewModel.select(cardID: displayedCardID)
        }
    }

    @objc private func rowClicked(_ gesture: NSClickGestureRecognizer) {
        // Rows are arranged in `renderedItems` order, so the row's index in
        // the stack resolves the clicked item (NSView's `tag` is get-only
        // in this SDK's Swift overlay).
        guard let row = gesture.view,
              let index = rowStack.arrangedSubviews.firstIndex(of: row),
              renderedItems.indices.contains(index)
        else { return }
        let item = renderedItems[index]
        displayedCardID = item.cardId
        // The card page header names the reopened submission: the phrase as
        // submitted (plan §3) and its local display time.
        cardHeaderLabel.stringValue =
            "\(item.phrase) — \(dateFormatter.string(from: item.lookedUpAt))"
        historyViewModel.select(cardID: item.cardId)
    }

    // MARK: - Rendering

    /// Rebuild the list page from the current list state: rows in server
    /// order, the empty state, the failure plus Retry, and the Load more
    /// control gated on `hasMore`.
    private func renderList(_ state: HistoryListState) {
        let previousCount = renderedItems.count
        renderedItems = state.items
        for subview in rowStack.arrangedSubviews {
            rowStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
        for item in state.items {
            let row = makeRow(item: item)
            rowStack.addArrangedSubview(row)
            row.widthAnchor.constraint(lessThanOrEqualTo: rowStack.widthAnchor).isActive = true
        }

        let showEmpty = state.items.isEmpty && !state.isLoading && state.failure == nil
        emptyLabel.isHidden = !showEmpty
        loadingLabel.isHidden = !state.isLoading
        errorLabel.isHidden = state.failure == nil
        if let failure = state.failure {
            errorLabel.stringValue = failure.message
        }
        retryButton.isHidden = state.failure == nil

        // Load more is available only at a known page boundary with nothing
        // in flight and no failure pending (a failure offers its own Retry);
        // while a page loads the control is disabled and labelled so a
        // second tap cannot race the first.
        let canLoadMore = state.hasMore
            && !state.isLoading && !state.isLoadingMore && state.failure == nil
        loadMoreButton.isHidden = !canLoadMore && !state.isLoadingMore
        loadMoreButton.isEnabled = canLoadMore
        loadMoreButton.title = state.isLoadingMore ? "Loading…" : "Load more"

        sizeViewport(listScrollView, document: rowStack,
                     heightConstraint: listViewportHeight)
        // A fresh or replaced list opens at its top; an appended page keeps
        // the reader's position.
        if state.items.count <= previousCount || previousCount == 0 {
            listScrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))
        }

        onResize?()
    }

    /// Mirror the selection state onto the card page: the reopened current
    /// card through the T-012 result view, or the loading/failure states.
    private func renderCard(_ state: HistoryCardState) {
        switch state {
        case .idle:
            showListPage()
        case .loading(let cardID):
            displayedCardID = cardID
            showCardPage()
            // The header keeps the phrase and time set by the row click.
            cardLoadingLabel.isHidden = false
            cardErrorLabel.isHidden = true
            cardRetryButton.isHidden = true
            resultCardView.clear()
            sizeViewport(cardScrollView, document: resultCardView,
                         heightConstraint: cardViewportHeight)
        case .loaded(let cardID, let card):
            displayedCardID = cardID
            showCardPage()
            cardLoadingLabel.isHidden = true
            cardErrorLabel.isHidden = true
            cardRetryButton.isHidden = true
            resultCardView.renderCard(card)
            sizeViewport(cardScrollView, document: resultCardView,
                         heightConstraint: cardViewportHeight)
            // Open the card at its top: the view is flipped, so the
            // document origin is the top of the content.
            cardScrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))
        case .failed(let cardID, let failure):
            displayedCardID = cardID
            showCardPage()
            cardLoadingLabel.isHidden = true
            cardErrorLabel.isHidden = false
            cardErrorLabel.stringValue = failure.message
            cardRetryButton.isHidden = false
            resultCardView.clear()
            sizeViewport(cardScrollView, document: resultCardView,
                         heightConstraint: cardViewportHeight)
        }
        onResize?()
    }

    private func showListPage() {
        cardContainer.isHidden = true
        listContainer.isHidden = false
    }

    private func showCardPage() {
        cardContainer.isHidden = false
        listContainer.isHidden = true
    }

    /// Size a scroll viewport to its document's content height, capped like
    /// the lookup result viewport; beyond the cap the content scrolls.
    private func sizeViewport(_ scroll: NSScrollView,
                              document: NSView,
                              heightConstraint: NSLayoutConstraint) {
        document.layoutSubtreeIfNeeded()
        let contentHeight = document.fittingSize.height
        heightConstraint.constant = min(max(contentHeight, 0),
                                        RootView.maximumResultViewportHeight)
    }

    /// One history row: the submitted phrase (kept as submitted, plan §3)
    /// and the local display time, clickable as a whole row.
    private func makeRow(item: HistoryItem) -> NSView {
        let row = NSStackView()
        row.orientation = .vertical
        row.alignment = .leading
        row.spacing = 2
        row.translatesAutoresizingMaskIntoConstraints = false

        let phrase = NSTextField(wrappingLabelWithString: item.phrase)
        phrase.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .medium)
        phrase.maximumNumberOfLines = 0
        phrase.lineBreakMode = .byWordWrapping
        phrase.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        phrase.translatesAutoresizingMaskIntoConstraints = false

        let time = NSTextField(labelWithString: dateFormatter.string(from: item.lookedUpAt))
        time.font = NSFont.systemFont(ofSize: 10)
        time.textColor = .secondaryLabelColor
        time.translatesAutoresizingMaskIntoConstraints = false

        row.addArrangedSubview(phrase)
        row.addArrangedSubview(time)
        phrase.widthAnchor.constraint(lessThanOrEqualTo: row.widthAnchor).isActive = true

        let click = NSClickGestureRecognizer(target: self,
                                             action: #selector(rowClicked(_:)))
        row.addGestureRecognizer(click)
        return row
    }
}