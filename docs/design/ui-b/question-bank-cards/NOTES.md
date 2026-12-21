# Question-bank cards — flashcard flow and recommended-bank UI preview

This folder contains the high-fidelity visual reference for the v0.0.14 flashcard rework and the
appended recommended-bank / recommended-question UI refactor. It was rendered from local HTML with
synthetic data before/alongside the Compose implementation and is **not** a real Compose or
real-device screenshot; real-device visual verification is still pending.

- `preview.html` — source for the nine-frame flow (six flashcard frames + three recommended-bank / recommended-question UI frames).
- `preview.png` — rendered with headless Chrome from the local HTML file at 2500px wide (2500×2200).

## Synthetic data

All titles, questions, answers, tags, update times, counts, and mastery counts are synthetic and exist only for the
preview. No user data, imported bank content, or credentials are included.

## Frames covered

1. Bank picker with clean rounded bank cards, question/mastery summary, and local-only privacy note.
2. Flashcard collapsed state: minimal top bar (back, switchable bank title with chevron, compact
   `1 / 49` position, 3dp progress bar), centered 24dp rounded flashcard with metadata badges and
   colored mastery badge, gentle **点击卡片查看参考答案** hint, lightweight pager chevrons/swipe hint,
   and the bottom three-level mastery dock (Not mastered coral selected / Learning amber / Mastered
   emerald).
3. Flashcard expanded state: tapping the card reveals the reference answer in place with a smooth
   transition and internal vertical scrolling for long answers; the Learning dock option is filled
   and the card badge/top mastery counts refresh immediately without removing the card.
4. Concise no-answer state: shows only **暂无参考答案** without a dead tap hint or empty expand button.
5. 320dp narrow-screen English long-question layout with bilingual labels, wrapped dock labels, and
   the same flashcard structure.
6. Mock Interview setup question-bank area with the direct **Question-bank cards** entry, noting that
   returning restores the original mock-interview page with session, drafts, and flow preserved.
7. Refactored built-in recommended-bank main card in the up-to-date state: bank name, MIT/source
   micro-badges, question/category stat capsules, last-check/update times, primary **Start flashcards**
   and secondary **Check for updates** actions, and tucked default-retrieval/source/re-import controls.
   Under it, the Local Knowledge Base home keeps **Recommended for your Resume & JD** as a compact
   entry card only: title, one-line stat capsule (matched categories · high-relevance questions),
   and a primary **View recommended questions** button, with no category chips or question cards
   rendered directly on the home page.
8. Recommended-bank main card failure/loading state: clear loading indicator, understandable failure
   message and **Retry** entry, preserving the same card hierarchy and secondary controls.
9. Dedicated full-screen **Recommended questions** page opened from the compact home entry card:
   minimal top bar with back (plus system back returning to the knowledge home), profile summary and
   stat capsule, single-row horizontally scrollable category filter capsules (`LazyRow`), and rounded
   question cards with a title, 1–2 concise match tags, and a smoothly expandable/collapsible
   reference answer (the expanded card is shown on the second item).

## Coverage and limitation

The preview covers the flashcard layout, left/right pager affordance, tap-to-reveal/hide answer,
three-level mastery dock order and colors, immediate badge/progress refresh, no-answer empty state,
bilingual labels, narrow-screen layout, the Mock Interview direct entry, the refactored recommended-bank
main card (badges, stat capsules, update times, primary/secondary actions, loading/latest/error+retry
states), the compact recommended entry card on the Local Knowledge Base home, and the dedicated
full-screen recommended questions page (minimal top bar/back, single-row horizontally scrollable
category capsules, rounded cards with 1–2 concise match tags and expandable reference answers). It is
an HTML-rendered visual reference using synthetic data, not a real Compose or real-device screenshot;
the Compose implementation follows the same Scheme B tokens, shared mastery colors, and 12sp typography
floor. Real-device visual verification remains pending the acceptance flow.

The v0.0.14 UI compaction pass is implemented in Compose on top of these frames: the Local Knowledge
Base home library list, document management and import/search/remote-sync forms, Wrong-Question Book
privacy/recommendation/manual-add/filter sections and per-question answers, History search/settings
cards, Mock Interview setup/report/per-question sections, Materials/Diagnostics/Model settings/
Screenshot Q&A/Technical Vocabulary secondary cards all default to compact summary headers with an
expand/collapse chevron, saved expansion state, and back-key collapse while keeping every original
action reachable after expanding. This HTML file is retained as the visual reference for the
flashcard and recommended-question frames and was not re-rendered to add separate compaction frames;
it remains a synthetic HTML reference rather than a real Compose screenshot.
