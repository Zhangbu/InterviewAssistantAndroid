# Question-bank cards — main-flow preview

This folder contains the viewable main-flow preview created before the Compose implementation and
updated for the Mock Interview direct entry (AI-122).

- `preview.html` — source for the six-frame sketch.
- `preview.png` — rendered at 2500×1000 with headless Chrome from the local HTML file.

## Synthetic data

All titles, questions, answers, tags, and mastery counts are synthetic and exist only for the
preview. No user data, imported bank content, or credentials are included.

## Frames covered

1. Bank picker with question/mastery summary and local-only privacy note.
2. Question view with the reference answer collapsed (question first, metadata pills, mastery control).
3. Expanded reference answer with three-state mastery and Previous/Next actions.
4. Concise no-answer empty state (no empty expand button).
5. 320dp narrow-screen English long-question layout with stacked navigation buttons.
6. Mock Interview setup question-bank area with the direct **Question-bank cards** entry, note that
   returning restores the original mock-interview page with session, drafts, and flow preserved.

## Coverage and limitation

The preview covers the main browse flow, answer expansion, mastery selection, no-answer empty state,
bilingual labels, narrow-screen long-question layout, and the Mock Interview direct entry. It is an
HTML-rendered visual reference, not a real Compose screenshot; the Compose implementation follows the
same Scheme B components and 12sp typography floor. Real-device screenshots or Compose-rendered
screenshots are left to the acceptance flow with a rendering environment and remain pending visual
verification.
