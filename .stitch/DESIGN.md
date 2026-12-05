# Design System: vert-dl

## 1. Visual Theme & Atmosphere
A calm, high-craft mobile media downloader and offline FFmpeg audio studio. Designed for daily utility with restrained elegance: tactile surfaces, generous whitespace, hairline structural borders instead of heavy drop shadows, and zero visual clutter.
- **Density:** Daily App Balanced (5/10) — clear breathing room around each transfer card, crisp tabular telemetry for speeds and sizes.
- **Day Mode ("Warm Stone"):** Low-glare alabaster and linen neutrals that feel like matte archival paper — never stark blinding white.
- **Night Mode ("Muted Slate"):** Soft deep graphite and slate charcoal surfaces with muted seafoam sage accents — modern, calm, never pure black (`#000000`) and never flashy neon.

## 2. Color Palette & Roles

### Day Mode — Warm Stone (Low-Glare Light)
- **Warm Alabaster** (`#F2F1ED`) — Primary screen canvas background
- **Linen Surface** (`#F8F7F4`) — Primary card and bottom-sheet container fill
- **Soft Pebble** (`#EAE8E2`) — Elevated containers, input fills, navigation bar surface
- **Muted Clay** (`#E1DFD8`) — Subtle secondary surface & inactive progress track
- **Deep Slate Ink** (`#1C211F`) — Primary headlines, file titles, primary labels
- **Muted Olive-Slate** (`#5A635E`) — Secondary metadata, timestamps, subtitles
- **Stone Whisper** (`#DCDAD3`) — 1px hairline structural card borders and dividers
- **Mineral Sage-Teal** (`#2B6E63`) — Single primary accent for primary CTAs, active tabs, progress bars, focus rings
- **Mist Sage** (`#DCECE8`) — Soft accent container fill for active nav pill, selected chips, badges
- **Deep Pine Ink** (`#143D36`) — High-contrast text/icons on Mist Sage containers
- **Calm Sage Success** (`#3E8E68`) — Completed download states and verified badges
- **Warm Amber** (`#B87D3B`) — Paused, queued, or resolving states
- **Muted Terracotta** (`#B84A4A`) — Error states and destructive actions

### Night Mode — Muted Slate (Calm Dark)
- **Deep Graphite** (`#121514`) — Primary screen canvas background (never `#000000`)
- **Elevated Slate** (`#1A1E1D`) — Primary card and bottom-sheet container fill
- **Soft Charcoal** (`#232826`) — Elevated containers, input fills, navigation bar surface
- **Dark Slate Track** (`#2C3330`) — Inactive progress track and subtle dividers
- **Soft Mist** (`#E6E8E6`) — Primary headlines, file titles, primary labels
- **Calm Pewter** (`#949E99`) — Secondary metadata, timestamps, subtitles
- **Subtle Slate Line** (`#2C3330`) — 1px hairline card borders
- **Muted Seafoam Sage** (`#6BB5A6`) — Single primary accent for CTAs, active progress, focus rings (desaturated, zero neon glow)
- **Deep Pine Tint** (`#1E332F`) — Soft accent container fill for active nav pill, selected chips, badges
- **Pale Seafoam Ink** (`#C5E6DF`) — High-contrast text/icons on Deep Pine Tint
- **Soft Emerald Success** (`#6BC297`) — Completed download states
- **Muted Sand Amber** (`#D6A468`) — Paused, queued, or resolving states
- **Soft Clay Rose** (`#D97A7A`) — Error states and destructive actions

## 3. Typography Rules
- **Display & UI Sans:** `Plus Jakarta Sans` — Tight tracking (`-0.02em`) on screen titles (`22sp` SemiBold), crisp `15sp` Medium for file names, `13sp` Regular for secondary descriptions.
- **Tabular Monospace:** `JetBrains Mono` — Strictly used for download speeds (`14.2 MB/s`), file sizes (`128.4 MB / 256.0 MB`), progress percentages (`64%`), thread counts (`8T`), bitrates (`192 kbps`), and chunk visualizations so live updating figures never jitter.
- **Banned:** `Inter`, generic serif fonts, screaming oversized display headers, decorative all-caps `LABEL // YEAR` tags.

## 4. Component Stylings
- **Cards:** `16dp` rounded corners, flat Linen (`#F8F7F4`) or Elevated Slate (`#1A1E1D`) fill with a crisp `1dp` hairline border (`#DCDAD3` / `#2C3330`). No drop shadows or outer glows. Generous `16dp` internal padding.
- **Buttons:** `12dp` rounded corners, `48dp` minimum touch height. Primary CTA uses solid accent fill (`#2B6E63` Day / `#6BB5A6` Night) with high-contrast label; secondary actions use subtle tinted or hairline-outlined buttons.
- **Filter & Status Chips:** Full pill (`999dp` radius), `32dp` height, muted tinted fill when active, hairline outline when inactive.
- **Inputs:** `12dp` rounded corners, Soft Pebble / Soft Charcoal fill with `1dp` border transitioning to accent on focus. Clear label above input.
- **Segmented Chunk Bar:** `6dp` rounded pill track showing individual parallel download chunks in soft accent tones without harsh glow.
- **Navigation Bar:** Clean 4-tab bottom bar (`Downloads`, `Browser`, `Converter`, `Settings`) separated by a subtle `1dp` top hairline, active item highlighted with a soft pill indicator (`Mist Sage` / `Deep Pine Tint`).
- **Floating Action Button:** Soft squircle (`16dp` radius) anchored bottom-right on Downloads for adding a new link.

## 5. Layout Principles
- Mobile-first single-column vertical flow with `16dp` horizontal screen gutters and `12dp` vertical card rhythm.
- Top header stays calm and uncluttered: `vert-dl` wordmark on the left, compact icon actions on the right (quick Day/Night toggle, folder shortcut, batch add).
- All interactive tap targets minimum `44dp x 44dp`.
- No overlapping floating overlays; every section occupies a clean spatial zone.

## 6. Motion & Interaction
- Smooth, understated spring transitions for tab switching, expanding chunk details, and theme toggling.
- Subtle progress fill interpolation with zero flashing or neon pulse effects.

## 7. Anti-Patterns (Strictly Banned)
- No pure `#000000` black or blinding `#FFFFFF` full-screen backgrounds.
- No neon glows, purple/cyan gradients, glassmorphism clutter, or flashy cyberpunk styling.
- No emojis in UI labels or buttons — use crisp minimalist Material Symbols / vector icons only.
- No fabricated metrics or filler marketing copy.
