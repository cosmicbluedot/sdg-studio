# SDG Studio Accessibility Conformance Report (VPAT 2.5 / WCAG 2.2 AA)

**Report Edition:** VPAT 2.5 (WCAG 2.2 Edition)  
**Product:** SDG Studio Web UI  
**Product Version:** `0.11.0`  
**Report Date:** 2026-12-27  
**Contact:** See [GitHub Repository](https://github.com/cosmicbluedot/sdg-studio)

> **Scope Note:** This report documents conformance based on automated `axe-core` WCAG 2.2 Level A and Level AA checks, Playwright end-to-end keyboard navigation tests, Vitest component unit tests, and source-level inspection of SDG Studio's UI controls. No external third-party audit certification is claimed.

---

## Applicable Standards & Guidelines

| Standard / Guideline | Included in Report |
|---|---|
| [WCAG 2.2](https://www.w3.org/TR/WCAG22/) Level A | Yes |
| [WCAG 2.2](https://www.w3.org/TR/WCAG22/) Level AA | Yes |
| [WCAG 2.2](https://www.w3.org/TR/WCAG22/) Level AAA | No |

---

## Evaluation Methods & Verification Evidence

SDG Studio's Web UI conformance is verified on every CI run and before release using the following automated checks and built-in controls:

1. **Automated `axe-core` WCAG 2.2 AA Suite (`sdg-e2e/tests/accessibility.spec.ts`):**
   - Executes `@axe-core/playwright` with tags `wcag2a`, `wcag2aa`, `wcag21a`, `wcag21aa`, and `wcag22aa` against all 10 major application routes (`Schema`, `Graph`, `Cross-Table Rules`, `Column Templates`, `Quality Gates`, `Integrate`, `Runs`, `Copy & Mask` Connections & PII Policy tabs, `Vending`, `Settings`, and `Admin Portal`) in both **Light** and **Dark** color schemes (`setColorScheme`).
   - Waits for modal/drawer enter transitions and finite animations to reach opacity `>= 0.99` before analyzing final computed contrast.
   - Excludes third-party canvas/editor internals (`.react-flow__renderer` and `.cm-editor`) from automated `axe-core` scanning while providing accessible native alternatives (such as the `Graph | Table` ER view switcher and YAML diff/form controls).
2. **Keyboard Navigation E2E Verification (`sdg-e2e/tests/accessibility.spec.ts`):**
   - Verifies `Cmd/Ctrl+K` Command Palette opening, input focus, keyboard filtering, and `Escape` dismissal.
   - Verifies modal `Tab` focus containment and `Escape` dismissal, ER Graph control `aria-label`/`title` attributes, ER `Graph | Table` toggle (`ErRelationshipsTable`), and Table Studio column navigation (`ArrowDown` / `Enter` opening labeled `aside.sdg-studio-inspector`, `Escape` closing).
3. **Implemented UI Controls & Unit Tests (`sdg-ui/src/`):**
   - **Semantic Landmarks & Navigation (`App.tsx`, `AppHeader.tsx`, `AppSidebar.tsx`):** Uses Mantine `AppShell` header/navbar/main landmarks, `aria-current="page"` on active navigation links, `aria-label` on icon-only controls, and `:focus-visible` `2px` outlines (`styles.css`).
   - **Accessible ER Diagram (`ErDiagram.tsx`, `useErCanvasState.ts`, `ErRelationshipsTable.tsx`):** Supports `Graph | Table` view switching, roving-tabindex keyboard navigation (`Arrow` keys to traverse tables, `E` to cycle incident foreign keys with `aria-live="polite"` announcements, `Enter` to inspect, `/` or `Cmd/Ctrl+F` to focus search, `F` / `0` to fit view).
   - **Accessible Virtualized Data Grid (`PreviewDataTable.tsx`, `useVirtualRows.ts`):** Preserves native `<table>` semantics with `aria-rowcount`, `aria-colcount`, `aria-rowindex`, `scope="col"` headers, `aria-hidden="true"` presentation spacer rows, 2D arrow-key roving cell focus (`ArrowUp`/`ArrowDown`/`ArrowLeft`/`ArrowRight`/`Home`/`End`), `Cmd/Ctrl+C` active-cell copy, and `aria-invalid="true"` violation markers.
   - **Accessible Statistical Charts & Correlation Heatmap (`FidelityHistogramPanel.tsx`, `CorrelationHeatmapCanvas.tsx`):** Histograms render `<svg role="img" aria-labelledby>` with keyboard-focusable P10/Median/P90 marker buttons, `aria-live="polite"` readouts, and a **`View Data Table`** toggle. The `<canvas>` correlation heatmap provides keyboard/pointer cell inspection with an `aria-live="polite"` readout, a **`Show Accessible Matrix Table`** semantic `<Table>` toggle, and a colorblind-safe Okabe-Ito diverging palette (`#0072B2` Blue for `-1` and `#D55E00` Vermilion for `+1`) with luminance-selected foreground contrast (`#ffffff` / `#111827`).
   - **Reduced Motion & Contrast Preferences (`styles.css`, `ErDiagram.tsx`, `RunDetailInspectorCard.tsx`, `sdg-ui/src/test/setup.ts`):** Uses Mantine's `useReducedMotion` hook (tested via Vitest `window.matchMedia` `prefers-reduced-motion` stub) alongside CSS `@media (prefers-reduced-motion: reduce)`, `@media (prefers-contrast: more)`, and `@media (forced-colors: active)` rules.

---

## Terms Used in Conformance Level

| Term | Definition |
|---|---|
| **Supports** | The functionality of the product has at least one method that meets the criterion without known defects or meets with equivalent facilitation. |
| **Partially Supports** | Some functionality of the product does not meet the criterion. |
| **Does Not Support** | The majority of product functionality does not meet the criterion. |
| **Not Applicable** | The criterion is not relevant to the product. |

---

## WCAG 2.2 Report

### Table 1: Success Criteria, Level A

| Criteria | Conformance Level | Remarks and Explanations |
|---|---|---|
| **1.1.1 Non-text Content** | Supports | Icons inside buttons and navigation links use `aria-hidden="true"` alongside visible labels or explicit `aria-label` attributes (`AppHeader.tsx`, `AppSidebar.tsx`). Statistical SVGs provide `role="img"` and `<title>` via `aria-labelledby` (`FidelityHistogramPanel.tsx`). Canvas visualizations (`CorrelationHeatmapCanvas.tsx`, `ErDiagram.tsx`) pair with live-region readouts and semantic `<Table>` alternatives (`Show Accessible Matrix Table`, `ErRelationshipsTable`). |
| **1.2.1 Audio-only and Video-only (Prerecorded)** | Not Applicable | SDG Studio contains no prerecorded audio-only or video-only media. |
| **1.2.2 Captions (Prerecorded)** | Not Applicable | SDG Studio contains no prerecorded synchronized media. |
| **1.2.3 Audio Description or Media Alternative (Prerecorded)** | Not Applicable | SDG Studio contains no prerecorded synchronized media. |
| **1.3.1 Info and Relationships** | Supports | Application shell uses `<header>`, `<nav>`, and `<main>` landmarks via Mantine `AppShell`; tables use native `<table>`, `<thead>`, `<tbody>`, `<th scope="col">`, `aria-rowcount`, and `aria-colcount` (`PreviewDataTable.tsx`); virtualization spacers use `aria-hidden="true" role="presentation"`. |
| **1.3.2 Meaningful Sequence** | Supports | DOM order matches visual layout across workspace tabs, drawers, and `Parent -> Child Flow` preview stacking. |
| **1.3.3 Sensory Characteristics** | Supports | Rule violations, PII status, and statistical pass/drift indicators pair color badges with explicit text labels (`PK`, `FK`, `MASKED`, `PASS`, `DRIFT`, `FAILED`), `aria-invalid`, and numeric readouts. |
| **1.4.1 Use of Color** | Supports | Status badges, validation alerts, histogram markers (`#4f46e5` indigo / teal), and correlation heatmap cells (Okabe-Ito `#0072B2` Blue / `#D55E00` Vermilion diverging scale) combine color scales with text labels, numeric values, dashed/solid SVG strokes, and tabular alternatives. |
| **1.4.2 Audio Control** | Not Applicable | SDG Studio produces no audio output. |
| **2.1.1 Keyboard** | Partially Supports | Primary workflows are keyboard-operable: `Cmd/Ctrl+K` Command Palette, modal/drawer `Escape` dismissal, Table Studio column navigation (`Up`/`Down` + `Enter`), 2D arrow-key roving focus in `PreviewDataTable`, ER canvas navigation (`Arrows`, `E`, `Enter`, `/`, `F`, `0`), and `CorrelationHeatmapCanvas` cell navigation + matrix table toggle. Third-party CodeMirror 6 and React Flow edge-drag handles (`useErLinkMapping`) rely on pointer gestures for direct handle-to-handle dragging, with equivalent form-based creation in the `Logical Mappings` tab. |
| **2.1.2 No Keyboard Trap** | Supports | Modal dialogs and drawers trap focus appropriately while open and release cleanly on `Escape` or close button activation (`accessibility.spec.ts`). |
| **2.1.4 Character Key Shortcuts** | Supports | Single-key shortcuts on the ER canvas (`/`, `F`, `0`, `E`) guard against firing inside `INPUT`, `TEXTAREA`, `SELECT`, or `[role="dialog"]` elements (`useErSpotlightShortcut`, `useErCanvasKeyboardNav`). |
| **2.2.1 Timing Adjustable** | Not Applicable | SDG Studio imposes no user interaction time limits; SSE run streams (`useRunStream`) and preview timers do not expire active form input. |
| **2.2.2 Pause, Stop, Hide** | Supports | Active generation runs provide a **Cancel** control; `prefers-reduced-motion` disables CSS transitions and `ErDiagram` / `RunDetailInspectorCard` animations via `useReducedMotion`. |
| **2.3.1 Three Flashes or Below Threshold** | Supports | No flashing content above three flashes per second exists in any view. |
| **2.4.1 Bypass Blocks** | Supports | Structured landmarks (`<header>`, `<nav>`, `<main>`) and `Cmd/Ctrl+K` Command Palette allow direct jumping to any section, table, or action. |
| **2.4.2 Page Titled** | Supports | Document title updates per active project and section (`useWorkspaceNavigation.ts`). |
| **2.4.3 Focus Order** | Supports | Tab order follows visual top-to-bottom, left-to-right flow; drawers and dialogs move focus into the active overlay and return/close predictably. |
| **2.4.4 Link Purpose (In Context)** | Supports | Sidebar navigation items (`AppSidebar.tsx`) and buttons use descriptive labels and `aria-current="page"`. |
| **2.5.1 Pointer Gestures** | Supports | Zooming, panning, and edge inspection on the ER canvas have toolbar button equivalents (`Fit`, `Reset`, `ErRelationshipsTable`), and heatmap inspection has keyboard controls plus the matrix table toggle. |
| **2.5.2 Pointer Cancellation** | Supports | Standard button and menu actions execute on `click` (up-event) rather than `mousedown`. |
| **2.5.3 Label in Name** | Supports | Interactive controls expose accessible names matching their visible text labels (including `<VisuallyHidden>` suffix context where icons accompany short tokens). |
| **2.5.4 Motion Actuation** | Not Applicable | SDG Studio does not use device motion or orientation sensors. |
| **3.1.1 Language of Page** | Supports | `index.html` declares `lang="en"`. |
| **3.2.1 On Focus** | Supports | Focusing inputs, table cells, or marker buttons updates preview/status readouts without triggering unexpected navigation or context changes. |
| **3.2.2 On Input** | Supports | Editing rules or selecting values updates local draft state cleanly without unexpected submission; saves require explicit user action (`Save Changes` or `Cmd/Ctrl+S`). |
| **3.2.6 Consistent Help** | Supports | Help popovers (`RuleExamplePopover`), tooltips, and role guides appear in consistent positions across Views and Drawers. |
| **3.3.1 Error Identification** | Supports | Validation banners (`ValidationIssuesBanner`), `PreviewViolationBar`, and form fields identify errors in text and mark invalid preview cells with `aria-invalid="true"`. |
| **3.3.2 Labels or Instructions** | Supports | Form inputs, selects, and search fields provide visible labels or `aria-label` attributes (`aria-label="Active project"`, `"Search tables, columns, rules, or actions..."`). |
| **3.3.7 Redundant Entry** | Supports | Draft edits, table scope, and connection form inputs persist across in-app views without requiring re-entry during a session. |
| **4.1.1 Parsing** | Supports | Rendered HTML5/JSX output avoids duplicate IDs (using React `useId()`) and invalid nesting. |
| **4.1.2 Name, Role, Value** | Supports | Custom interactive controls use native `<button>`, Mantine accessible primitives, `aria-expanded`, `aria-pressed`, `aria-current`, and `aria-label`, verified across 10 routes in Light and Dark themes by `axe-core`. |

---

### Table 2: Success Criteria, Level AA

| Criteria | Conformance Level | Remarks and Explanations |
|---|---|---|
| **1.2.4 Captions (Live)** | Not Applicable | SDG Studio contains no live synchronized media. |
| **1.2.5 Audio Description (Prerecorded)** | Not Applicable | SDG Studio contains no prerecorded video content. |
| **1.3.4 Orientation** | Supports | Responsive `AppShell` and grid layouts operate in both portrait and landscape viewports without locking orientation. |
| **1.3.5 Identify Input Purpose** | Supports | Standard input types (`text`, `password`, `email`, `number`) are used on sign-in and configuration fields. |
| **1.4.3 Contrast (Minimum)** | Supports | Light (`#fafafa` / `#ffffff` / `#09090b`) and Dark (`#0a0b0e` / `#111318` / `#f4f4f5`) surface tokens, `#4f46e5` indigo and teal accents, and badge/table text meet `>= 4.5:1` contrast, enforced automatically across all 10 routes by `axe-core` (`wcag2aa`). |
| **1.4.4 Resize Text** | Supports | Relative sizing and responsive wrapping allow browser zoom up to 200% without loss of content or overlapping controls. |
| **1.4.5 Images of Text** | Supports | All UI labels, badges, and tables render as live text; the SVG brand mark (`BrandMark`) is purely geometric. |
| **1.4.10 Reflow** | Supports | Layouts reflow cleanly at narrow viewports (`hiddenFrom="md"` mobile drawer toggle in `AppHeader.tsx`) and scroll horizontal data tables inside bounded containers. |
| **1.4.11 Non-text Contrast** | Supports | Input borders (`--sdg-border-strong`), `:focus-visible` outlines, chart bars/lines, and heatmap cell borders meet `>= 3:1` graphical contrast, with `@media (prefers-contrast: more)` and `@media (forced-colors: active)` overrides in `styles.css`. |
| **1.4.12 Text Spacing** | Supports | Components tolerate user text-spacing overrides without clipping fixed-height labels; truncated table cells retain full values in the DOM. |
| **1.4.13 Content on Hover or Focus** | Supports | Tooltips and popovers dismiss on `Escape` and do not obscure unrelated interactive controls indefinitely. |
| **2.4.5 Multiple Ways** | Supports | Every project section and table is reachable via the left sidebar (`AppSidebar`), breadcrumb/table switchers, URL routing, and the `Cmd/Ctrl+K` Command Palette. |
| **2.4.6 Headings and Labels** | Supports | Pages and drawers use descriptive headings and section labels (`Schema`, `Graph`, `Rules & Gates`, `Generate`, `Copy & Mask`, `Vending`, `Integrate`, `Settings`, `Admin Portal`). |
| **2.4.7 Focus Visible** | Supports | Global `:focus-visible` rule renders a `2px solid var(--mantine-color-indigo-6)` outline with `2px` offset (`styles.css`), plus `Highlight` outline in `forced-colors` mode. |
| **2.4.11 Focus Not Obscured (Minimum)** | Supports | Sticky headers (`56px`) and docked drawers keep focused elements unobstructed; `scrollToIndex` in `useVirtualRows.ts` scrolls focused virtualized rows into view. |
| **2.5.7 Dragging Movements** | Supports | Sidebar resizing, ER canvas panning, and FK link creation all have non-dragging alternatives (reset/fit toolbar buttons, `Logical Mappings` modal, `Graph | Table` view). |
| **2.5.8 Target Size (Minimum)** | Supports | Buttons, icon triggers, pagination controls, and interactive badges meet the `>= 24x24px` WCAG 2.2 AA minimum target size (`axe-core` `wcag22aa` verified). |
| **3.1.2 Language of Parts** | Not Applicable | The interface is presented consistently in English (`lang="en"`), with SQL/YAML code identifiers rendered in monospace blocks. |
| **3.2.3 Consistent Navigation** | Supports | Global header (`AppHeader`) and left sidebar (`AppSidebar`) remain consistent across all project views. |
| **3.2.4 Consistent Identification** | Supports | Recurring controls (`Save Changes`, `Undo`, `Live Preview`, `View Data Table`, `Open Column Inspector`) use consistent labels and icons across views. |
| **3.3.3 Error Suggestion** | Supports | `RuleConflictAnalyzer` quick-fix banners and RFC 9457 `ProblemDetail` messages explain actionable fixes (including 1-click **Fix** buttons). |
| **3.3.4 Error Prevention (Legal, Financial, Data)** | Supports | Destructive actions (`Delete Project`, `CLEAN_RECREATE` target schema DDL provisioning, `Rollback`) require explicit confirmation dialogs or typed confirmation tokens; rule edits stay in an undoable local draft until saved with `If-Match` concurrency checks. |
| **3.3.8 Accessible Authentication (Minimum)** | Supports | OIDC BFF sign-in delegates authentication to the enterprise IdP (`Entra ID`, `Keycloak`, `Okta`, `Google Workspace`) without cognitive function puzzles, and supports standard password managers. |
| **4.1.3 Status Messages** | Supports | Dynamic status updates use `aria-live="polite"` (ER keyboard announcements, `PreviewDataTable` / `ValidationIssuesBanner` status, histogram markers, `CorrelationHeatmapCanvas` cell readouts, pagination bars, and `SqlWorkbenchDrawer` `role="status"`). |
