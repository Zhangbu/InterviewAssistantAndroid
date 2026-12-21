# Question-bank cards — flashcard flow preview

This folder contains the high-fidelity visual reference for the v0.0.14 flashcard rework. It was
rendered from local HTML with synthetic data before the Compose implementation and is **not** a
real Compose or real-device screenshot.

- `preview.html` — source for the six-frame flashcard flow.
- `preview.png` — rendered at 2500×1000 with headless Chrome from the local HTML file.

## Synthetic data

All titles, questions, answers, tags, and mastery counts are synthetic and exist only for the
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

## Coverage and limitation

The preview covers the flashcard layout, left/right pager affordance, tap-to-reveal/hide answer,
three-level mastery dock order and colors, immediate badge/progress refresh, no-answer empty state,
bilingual labels, narrow-screen layout, and the Mock Interview direct entry. It is an HTML-rendered
visual reference, not a real Compose screenshot; the Compose implementation follows the same Scheme B
tokens, shared mastery colors, and 12sp typography floor. Real-device or Compose-rendered screenshots
remain pending the acceptance flow with a rendering environment.
