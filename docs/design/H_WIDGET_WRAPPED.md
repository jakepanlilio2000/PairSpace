# H — Doodle canvas, live canvas widget and Couple Wrapped (v1.1 power upgrades)

Status: **implemented in 1.1.0** on `feat/v1-1-power-upgrades`. It remains the implementation
contract for the doodle canvas, the live canvas widget, Couple Wrapped and the `canvas.post` sync
seam; the shipped tree follows §1–§5 and the convergence rules of §8, and the final manifest pins are
49 activities, 6 receivers, 1 provider, 34 export keys, 34 tables and version 6.

Branch: `feat/v1-1-power-upgrades`. Package root `com.pairspace.app`; source root
`src/app/src/main/java/com/pairspace/app/` (written `<src>/…`); resources `src/app/src/main/res/`.

Companion documents, in the order they should be read:
[`PROJECT_INDEX.md`](../../PROJECT_INDEX.md) (feature map, invariants, manifest inventory),
[`AGENTS.md`](../../AGENTS.md) (privacy contract, quality gates),
[`A_SCHEMA_DOMAIN.md`](A_SCHEMA_DOMAIN.md) (v6 schema wave, media-directory pattern, pure-engine house style),
[`B_SYNC_PAIRING.md`](B_SYNC_PAIRING.md) (transport, `FrameCodec`/`SyncMerge`, the reserved v7 slot),
[`C_UI_NAV.md`](C_UI_NAV.md) (hub shape, RemoteViews rules, redaction rule),
[`D_INTEGRATION_AUDIT.md`](D_INTEGRATION_AUDIT.md) (current gate evidence).

Grounding: this design was written against the tree at `ae93c54` and every count/name below was read
from the current sources (manifest, the contract tests, `Repositories.exportData()`,
`App.wipeAllData()`, `Db.TABLES`, `MediaFiles`, both widget providers, `WidgetRefresh`,
`Ui`/`Colorful`/`Theme`, `SettingsStore`, `AppLock`, `ScreenCaptureGuard`, `PhotoCropperActivity`,
`ImageDecode`, `LanTransport`/`FrameCodec`/`SyncMerge`).

**Read §8 before touching a file.** The wave is implemented by parallel agents, and two v1.1 files
already exist on the branch with a different shape than this contract
(`src/app/src/main/java/com/pairspace/app/domain/CoupleWrapped.kt` and
`.../domain/DoodlePayload.kt`). §8 lists every divergence and the exact convergence step, so an
implementer never has to choose between this note and the tree by guesswork.

---

## 0. Scope, decisions at a glance

Three features, one payload contract, one wiring change:

| # | Deliverable | New files (main) | New files (test) |
|---|---|---|---|
| 1 | Doodle canvas | `<src>/domain/Doodle.kt`, `<src>/features/doodle/{DoodleActivity,DoodleView,DoodleRenderer,DoodleStore,DoodleMetaCodec}.kt` | `DoodleDocumentTest`, `DoodleRulesTest`, `DoodleMetaCodecTest` |
| 2 | Live canvas widget | `<src>/features/widget/{LiveCanvasWidgetProvider,WidgetRequestCodes}.kt`, `<src>/domain/CanvasWidget.kt`, `res/xml/live_canvas_widget_info.xml`, `res/layout/{widget_live_canvas,widget_live_canvas_placeholder}.xml` | `CanvasWidgetTest`, `WidgetRequestCodesTest` |
| 3 | Couple Wrapped | `<src>/domain/CoupleWrapped.kt`, `<src>/features/wrapped/{WrappedActivity,WrappedCardRenderer,WrappedPoster,WrappedSourcesLoader}.kt`, `<src>/features/share/ShareProvider.kt` | `CoupleWrappedPeriodTest`, `CoupleWrappedTest`, `WrappedCardsTest` |
| 4 | Sync payload | `<src>/pairing/CanvasTransfer.kt` | `CanvasTransferTest` |
| 5 | Wiring | `AndroidManifest.xml`, `App.kt`, `Repositories.kt` (export block), `MediaFiles.kt`, `WidgetRefresh.kt`, `WidgetRedaction.kt`, `RoadmapHubActivity.kt`, `res/values/strings_{doodle,wrapped}.xml`, `res/values/strings.xml` | the existing contract classes + their pin deltas (§5.4, owner H) |

### 0.1 Invariants this change must not break

1. **Private by default.** `DoodleActivity`, `WrappedActivity` and the share provider are
   `exported="false"`; the canvas widget receiver is exported **solely** for
   `android.appwidget.action.APPWIDGET_UPDATE` (the platform discovers app widgets through it) and
   `onUpdate` filters ids against the ids it really manages, exactly like the two existing
   providers (`appWidgetIds.filter { it in managedIds(...) }`).
2. **No new dependency, no new permission, no service.** Storage stays `SQLiteOpenHelper` +
   `SharedPreferences`; PNG export uses a hand-written framework `ContentProvider` (§4.6) because
   AndroidX is forbidden and `androidx.core.content.FileProvider` is therefore unavailable.
   Permissions stay exactly **10**.
3. **App lock owns `FLAG_SECURE`.** No screen sets it; `BaseActivity` does, and only while the lock
   is on. Every new screen installs `ScreenCaptureGuard.install(this)` in `onResume`.
4. **Registry discipline.** Every new table, media directory and preferences key lands in
   `Repositories.exportData()` **and** `App.wipeAllData()` in the same change. This design adds one
   preferences store (`pairspace_canvas`), one media directory (`filesDir/doodles`) and one export
   key (`doodles`) — no table, therefore no `VERSION` bump and no v7 collision with
   `B_SYNC_PAIRING` §3.1 (§1.6 explains that choice).
5. **Never render epoch 0.** A missing date renders as a word, never `1970`; counts are singular in
   the 0/1 case.
6. **Palette tokens only for chrome.** The one documented exception is drawing *content* (§1.2.3):
   brush colours and the paper colour are stored pixels, so they are theme-independent constants in
   the pure engine — the same precedent as `Ui.AVATAR_INK` and `Palette.cropScrim`.
7. **Off-main for everything expensive.** Bitmap decode, encode, hash, SQLite and JSON writes run on
   `App.io` (or `BaseActivity.runIo`); providers use `goAsync()` and finish it in `finally`.
8. **Licensing.** Every new `.kt` starts with `// SPDX-License-Identifier: Apache-2.0`.

### 0.2 What changes in the product, in one table

| Surface | Before | After |
|---|---|---|
| Activities | 46 (1 exported launcher + 45 private) | **48** (+`DoodleActivity`, +`WrappedActivity`, both private) |
| Receivers | 5 (2 exported widgets + 3 internal) | **6** (+`LiveCanvasWidgetProvider`, exported, `APPWIDGET_UPDATE` only) |
| Providers | 0 | **1** (`ShareProvider`, `exported="false"`, `grantUriPermissions="true"`) |
| Services | 0 | 0 |
| Permissions | 10 | 10 (unchanged) |
| Widget info files | 2 | **3** (`+ res/xml/live_canvas_widget_info.xml`, `updatePeriodMillis="0"`) |
| `Db.VERSION` / `TABLES` | 6 / 34 | 6 / 34 (**unchanged**) |
| Export keys | 33 | **34** (`+ "doodles"`) |
| Media directories | `albums`, `capsules`, `postcards` | **+ `doodles`** (`MediaKind.DOODLE`) |
| Hub | 4 groups / 12 tiles | 4 groups / **14 tiles** (no new group, caps still 4 per group) |
| JVM suite | 723 tests / 54 classes | ≈ 810 tests / **63** classes (54 + the 9 new classes listed in §5.6; the exact numbers are re-derived at gate time) |

### 0.3 Rejected alternatives (so implementation does not re-litigate them)

| Choice | Rejected because |
|---|---|
| SQLite `doodles` table in a v7 migration | `B_SYNC_PAIRING` §3.1 reserves v7 for `peers` + `sync_events`; a prefs-only store (the `BetaStore` reference pattern named in `AGENTS.md` §4) needs no migration, no `TABLES` pin and no version bump. Metadata volume is ≤ 500 rows. |
| `androidx.core.content.FileProvider` for PNG share | AndroidX is forbidden (no runtime libraries; `RoadmapNavContractTest` fails on the token). §4.6 implements the same content-URI contract by hand. |
| Storing strokes as a bitmap only | A bitmap cannot be undone, re-styled, re-exported at another size, or previewed cheaply. Strokes stay the model; bitmaps are the export artefact. |
| `ACTION_IMAGE_CAPTURE` / camera | `CAMERA` is a forbidden permission token in `ManifestContractTest`. The photo path is SAF `ACTION_OPEN_DOCUMENT` + the existing cropper. |
| A third bottom tab or a Home card for the doodle | `C_UI_NAV` §1.2 fixes the shell: one hub, three entry rows, no fifth tab. Both new screens mount in the hub (§5.1). |
| Computing Wrapped stats with new SQL aggregates | The pure engine plus existing capped reads (`checkIns.all()`, `locations.history(5_000)`, …) keeps `data/Db.kt` untouched and makes every rule JVM-testable; the data volumes are tiny (§4.5). |

---

## 1. Doodle canvas

### 1.1 Files and responsibilities

| File | Layer | Responsibility |
|---|---|---|
| `<src>/domain/Doodle.kt` | pure (no `android.*`) | document model, stroke rules, undo/redo, logical coordinate space, export sizing, caps, content palette, draft codec |
| `<src>/features/doodle/DoodleRenderer.kt` | android | the **single** stroke geometry implementation: draws a `DoodleDoc` into any `Canvas` at a given scale (used by the view and by the export) |
| `<src>/features/doodle/DoodleView.kt` | android | finger input, live preview, square measure, no allocation in `onDraw` |
| `<src>/features/doodle/DoodleActivity.kt` | android | screen, toolbars, SAF + cropper hand-off, save/delete, state, guard |
| `<src>/features/doodle/DoodleStore.kt` | android | `pairspace_canvas` preferences store: metadata list, id/hash lookups, export array, delete, wipe |
| `<src>/features/doodle/DoodleMetaCodec.kt` | JVM-testable (hand-written JSON, **no `org.json`**) | text ⇄ `DoodleMeta` list, tolerant decode — the part that is unit-tested |

`DoodleStore` is owned by `App` (`val canvas = DoodleStore(this)`) exactly like `App.beta`, so
`Repositories.exportData()` and `App.wipeAllData()` reach the same instance and the store has one
writer.

### 1.2 `domain/Doodle.kt` — the pure engine

```kotlin
// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

enum class DoodleKind { DOODLE, PHOTO }
enum class DoodleBackground { PAPER, NONE }
enum class BrushWidth(val logical: Float) {
    FINE(3f), MEDIUM(7f), BOLD(14f);
    companion object { fun of(index: Int): BrushWidth; fun indexOf(width: BrushWidth): Int }
}

/** One point in the res-independent logical canvas (`0f..Doodle.LOGICAL_SIZE` on both axes). */
data class DoodlePoint(val x: Float, val y: Float)

/** One committed stroke: a full stroke is one undo step. */
data class DoodleStroke(
    val points: List<DoodlePoint>,
    val colorIndex: Int,
    val widthStep: Int,
)

/** Undo is a stack of whole-stroke operations; `Clear` restores the strokes it removed. */
sealed interface DoodleEdit {
    data class Add(val stroke: DoodleStroke) : DoodleEdit
    data class Clear(val removed: List<DoodleStroke>) : DoodleEdit
}

/** The editable document. Immutable: every operation returns a new instance. */
data class DoodleDoc(
    val strokes: List<DoodleStroke> = emptyList(),
    val undoStack: List<DoodleEdit> = emptyList(),
    val redoStack: List<DoodleEdit> = emptyList(),
    val background: DoodleBackground = DoodleBackground.PAPER,
    /** `filesDir/doodles/<id>.webp` for a photo canvas; `null` for a plain doodle. */
    val photoPath: String? = null,
) {
    val kind: DoodleKind get() = if (photoPath == null) DoodleKind.DOODLE else DoodleKind.PHOTO
    val isEmpty: Boolean get() = strokes.isEmpty() && photoPath == null
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun add(stroke: DoodleStroke): DoodleDoc          // commit; clears redo; caps MAX_STROKES
    fun clear(): DoodleDoc                            // one undoable step
    fun undo(): DoodleDoc                             // no-op when canUndo is false
    fun redo(): DoodleDoc
    fun withBackground(background: DoodleBackground): DoodleDoc
    fun withPhoto(path: String?): DoodleDoc
}

/** One stored canvas: row metadata only, the bytes live in `filesDir/doodles`. */
data class DoodleMeta(
    val id: String,
    val kind: DoodleKind,
    val createdAtMs: Long,
    val senderId: String,
    val sha256: String,          // lowercase hex of the stored bytes
    val bytes: Long,
    val mime: String,            // image/png | image/webp
    val width: Int,
    val height: Int,
    val filePath: String,        // absolute, app-private
)

object Doodle {
    const val LOGICAL_SIZE = 1000f
    const val MAX_DIM_PX = 1024
    const val MAX_BYTES = 512 * 1024
    const val MAX_ITEMS = 500
    const val MAX_STROKES = 600
    const val MAX_POINTS_PER_STROKE = 4_000
    const val MIN_POINT_GAP = 2f
    const val UNDO_DEPTH = 100
    const val DRAFT_VERSION = 1

    /** Drawing *content* colours (ARGB), theme-independent on purpose (see §1.2.3). */
    const val PALETTE_SIZE = 8
    fun colorArgb(index: Int): Int            // 0..PALETTE_SIZE-1, clamped; no mutable array escapes
    const val PAPER_ARGB: Int = 0xFFFFF8F2.toInt()

    fun clampPoint(point: DoodlePoint): DoodlePoint
    fun appendPoint(stroke: DoodleStroke, point: DoodlePoint): DoodleStroke   // gap + point cap
    fun newStroke(point: DoodlePoint, colorIndex: Int, widthStep: Int): DoodleStroke
    fun normalizeColorIndex(index: Int): Int
    fun normalizeWidthStep(step: Int): Int
    fun exportSize(sourceWidth: Int, sourceHeight: Int, maxDim: Int = MAX_DIM_PX): Pair<Int, Int>
    fun fitScale(sourceWidth: Int, sourceHeight: Int, maxDim: Int = MAX_DIM_PX): Float
    fun strokeWidthPx(widthStep: Int, scale: Float): Float
    fun isWithinCap(bytes: Int): Boolean
    fun requiresSyncReencode(bytes: Int): Boolean
    fun fileExtension(kind: DoodleKind): String       // "png" | "webp"
    fun mimeOf(kind: DoodleKind): String
    fun validateForSync(kind: DoodleKind, bytes: Int, width: Int, height: Int): String?  // reason or null
    fun sanitize(meta: DoodleMeta): DoodleMeta        // clamp numbers, blank id/hash rejected by caller
    fun encodeDraft(doc: DoodleDoc): String           // rotation-safe Bundle payload
    fun decodeDraft(raw: String?): DoodleDoc          // tolerant: anything odd -> empty doc
    fun encodeDocKey(doc: DoodleDoc): String          // stable identity for "already saved?" checks
}
```

#### 1.2.1 Logical coordinate space (normative)

Stroke points are stored in a fixed **1000 × 1000 logical square**, not in view pixels. The view maps
`px = logical * scale` with `scale = min(width, height) / LOGICAL_SIZE`; the export maps with
`scale = targetPx / LOGICAL_SIZE`. Consequences, all of which are the reason for the choice:

* a rotation, a different phone or a 1024-pixel export render the same drawing;
* the stored metadata is resolution-independent (no "what size was this drawn at?" column);
* `exportSize` and `fitScale` are pure and unit-tested, so the widget and the export can never
  disagree about aspect.

`clampPoint` clamps every coordinate into `0f..LOGICAL_SIZE` (a finger dragged off the canvas keeps
drawing along the edge instead of leaking negative coordinates into the export).

#### 1.2.2 Editing rules (normative, all unit-tested)

1. **Commit on touch-up only.** A stroke enters the document on `ACTION_UP`/`ACTION_CANCEL`, so one
   undo step is one visible stroke. The in-flight stroke lives in the view, never in the document.
2. `appendPoint` refuses a point closer than `MIN_POINT_GAP` (2 logical units ≈ 2 px at 1000 px) to
   the previous one — a still finger must not add thousands of identical points — and stops at
   `MAX_POINTS_PER_STROKE`.
3. `add` clears the redo stack and stops at `MAX_STROKES` (the oldest stroke stays; the caller shows
   a "canvas is full, undo or save" hint).
4. `clear()` is **undoable**: it pushes `DoodleEdit.Clear(removed)`. `undo()` restores it.
5. The undo stack is capped at `UNDO_DEPTH` whole-stroke steps (memory bound; documented tradeoff —
   the oldest step is dropped, never the model).
6. `redo` is empty after any new stroke; `undo`/`redo` never throw and are no-ops at the ends.
7. `encodeDraft`/`decodeDraft` are the **only** Bundle codec: `v1|bg=P|N|photo=<path or ->|s:<color>,<w>,<x>,<y>;<x>,<y>|…`.
   Numbers are written with `Locale.ROOT` (`%.1f`), decoded with `toFloatOrNull`; anything malformed
   yields an empty document. Undo/redo stacks are intentionally **not** persisted (a rotation keeps
   the drawing, not its history — documented; persisting them could exceed the Bundle limit).
8. `encodeDocKey` is used to decide whether "Save" is a new item or an update of the loaded one; it
   is a stable string over committed strokes + background + photo path.

#### 1.2.3 Content palette (the one documented colour exception)

`Doodle.colorArgb(0..7)` is eight fixed ARGB constants — ink, terracotta, plum, teal, amber, moss,
sky, and the light-mode `Palettes.light.ink` — chosen to clear 3:1 against the paper. They are
**stored pixel content**: the PNG exported today must look the same in a future dark-mode export and
on the partner's phone, so they cannot be palette tokens. This follows the existing precedent:

* `Ui.AVATAR_INK` (`ui/Ui.kt`) — fixed ink on the light pastel avatar disc;
* `Palette.cropScrim` / `cropBorder` / `cropGrid` (`ui/Theme.kt`) — documented as identical in both
  palettes because they sit on arbitrary photo pixels.

Everything that is *chrome* (screen background, cards, buttons, chips, toolbar) uses `palette.*`
tokens only. The design note in the file must state exactly that sentence, so a reviewer does not
read the constants as an `AGENTS.md` §6 violation.

### 1.3 `DoodleView.kt`

```kotlin
class DoodleView(context: Context, private val palette: Palette) : View(context) {
    fun setDocument(doc: DoodleDoc)
    fun document(): DoodleDoc                 // committed strokes only (never the in-flight one)
    fun setBrush(colorIndex: Int, widthStep: Int)
    fun setReadOnly(readOnly: Boolean)        // the widget preview path is read-only
    fun contentDescriptionForTalkBack(): String
}
```

* **Measure:** square. `onMeasure` sets `side = min(measuredWidth, measuredHeight)` and reports
  `side × side`, so the canvas is always square regardless of the host layout (a 1024² export is then
  a pure scale).
* **Input:** `onTouchEvent` handles `ACTION_DOWN`/`MOVE`/`UP`/`CANCEL` for the **first pointer only**
  (`actionMasked` + `actionIndex`/pointer id check, so a second finger cannot corrupt a stroke); a
  down calls `parent?.requestDisallowInterceptTouchEvent(true)`. `ACTION_UP`/`CANCEL` commits.
  Returns `true` for a claimable region only; a `readOnly` view returns `false`.
* **Draw:** no allocation in `onDraw`. Two `Paint`s (stroke, background) and two reusable `Path`s are
  fields. The committed document is drawn through `DoodleRenderer.draw(canvas, doc, logicalOffsetX,
  logicalOffsetY, scale)`, then the in-flight stroke, then nothing else. Anti-alias on, `Cap.ROUND`,
  `Join.ROUND`, `Style.STROKE`.
* **Paper:** `DoodleBackground.PAPER` fills `PAPER_ARGB`; `NONE` leaves the canvas transparent over
  the screen's `palette.surfaceAlt` so the stored PNG keeps alpha.
* **No bitmap** is created by the view: the export allocates the only bitmap, on `App.io`.
* **Accessibility:** `contentDescription` = "Drawing canvas", plus an `announceForAccessibility` of
  the undo/clear results from the activity (the view itself stays a single node).
* **No `setLayerType(LAYER_TYPE_SOFTWARE)`**, no `ScaleGestureDetector`, no scrolling parent (§1.4).

### 1.4 `DoodleActivity.kt` — screen contract

`BaseActivity`, `exported="false"`, `initialisePalette()` then `ui = Ui(this, palette)`,
`ScreenCaptureGuard.install(this)` in `onResume` (single call, no callback), draft restored in
`onCreate`, state written in `onSaveInstanceState`.

Vertical layout, no scroll wrapping the canvas (the canvas owns its gestures):

| Zone | Content | Notes |
|---|---|---|
| Top bar | `ui.topBar(getString(R.string.doodle_title)) { finish() }` | 48 dp back target |
| Canvas | `FrameLayout` containing `DoodleView` + a centred "hint" `TextView` while empty | square, fills the width, `palette.surfaceAlt` behind it |
| Colour row | 8 swatches, 44 dp visual in a 48 dp target (`ui.minTarget`) | content colour from `Doodle.colorArgb(i)`; selected swatch gets a 2 dp `palette.ink` ring, unselected a `palette.line` ring; `contentDescription` = colour name |
| Tool row | `Fine` / `Medium` / `Bold` chips, `Paper` / `None` background chips, `Undo`, `Clear` | `ui.chip` for the width steps, `ui.ghostButton` for Undo/Clear; Undo disabled while `!canUndo`; Clear behind `ui.confirm` when the canvas is non-empty |
| Photo row | `ui.secondaryButton(getString(R.string.doodle_add_photo))`, `ui.ghostButton("Remove photo")` when present | SAF + cropper, §1.5 |
| Footer | `ui.submitButton(getString(R.string.doodle_save))`, `ui.ghostButton("Delete")` when editing a stored item | single-flight save; delete behind `ui.confirm` |
| Meta | stored count + storage size (`MediaFiles`-style, off-main) | only when a list exists |

Behaviour:

* **Empty state** is not a separate screen: an empty document shows the canvas plus a caption
  ("Draw something for the other phone.") and a primary `Save` action that stays disabled until the
  document is non-empty (`doc.isEmpty`).
* **Save** (§1.6) is single-flight via `ui.submitButton`, runs the whole pipeline on `runIo`, and
  posts the result. On success: `ui.toast`, `WidgetRefresh.requestAll(this)`, then finish (or stay
  when the user is editing an existing item, keyed by `selectedId`).
* **Deep link:** `EXTRA_OPEN = "extra_open"`, `OPEN_DOODLE = "open_doodle"`, handled in `onCreate`
  **and** `onNewIntent`; the value opens the editor in draw mode with the brush selected (the widget's
  "tap to reply"). It never clears the task.
* **State keys:** `doodle_state_draft` (`Doodle.encodeDraft`), `doodle_state_color`,
  `doodle_state_width`, `doodle_state_background`, `doodle_state_selected_id`,
  `doodle_state_photo_path`. Restored before the first frame; `themeChangePending() || isGone()`
  guards every async callback (BaseActivity recreates on a palette change).
* **Private:** the screen holds a user drawing; while the app lock is on, `BaseActivity` already has
  `FLAG_SECURE`, and `ScreenCaptureGuard` observes captures when it is off (identical to the other
  private screens; no bespoke copy about screenshots).

### 1.5 Photo path — SAF plus `PhotoCropperActivity`, reused exactly

The cropper is **not modified**. Its contract (`<src>/features/cropper/PhotoCropperActivity.kt`) is
reused verbatim: `startActivityForResult(PhotoCropperActivity.intent(this, stagedPath, aspect, maxEdge),
PhotoCropperActivity.RC_CROP)`, `RESULT_OK` + `EXTRA_OUTPUT` = absolute path of the cropped JPEG in
`filesDir/store/photos`, `RESULT_CANCELED` = nothing written.

```text
1  "Add photo"  →  Intent(Intent.ACTION_OPEN_DOCUMENT)
                     .addCategory(CATEGORY_OPENABLE).type = "image/*"
                     startActivityForResult(RC_PICK_IMAGE)                  (same shape as SharedAlbumsActivity §"picker")
2  onActivityResult(RESULT_OK, data.data) → runIo { readBounded(uri, LocalStorageProvider.MAX_INPUT_BYTES) }
3  staged = providers.storage.saveImage(bytes, extension)                   (LocalStorageProvider: ≤1600 px JPEG)
4  startActivityForResult(PhotoCropperActivity.intent(this, staged, CropMath.ASPECT_SQUARE, 1024), RC_CROP)
5  onActivityResult(RC_CROP, RESULT_OK) → croppedPath = data.getStringExtra(EXTRA_OUTPUT)
6  runIo {
       bytes = read(croppedPath); bitmap = ImageDecode.sampled(croppedPath, Doodle.MAX_DIM_PX)
       re-encode to WebP q90 at ≤ 1024 px  →  MediaFiles.copy(context, MediaKind.DOODLE, bytes, "webp")
       providers.storage.delete(croppedPath)          // the intermediate app photo is not kept
       doc = doc.withPhoto(doodlePhotoPath)            // strokes stay on top of the photo
   }
7  WidgetRefresh.requestAll(this)  // only after a save, not on pick
```

Rules:

* `CropMath.ASPECT_SQUARE` keeps the canvas square; `EXTRA_MAX_EDGE = 1024` matches
  `Doodle.MAX_DIM_PX` so the cropper is the only place that decodes the source at scale.
* A cancel at any step leaves the current document untouched; the staged/cropped intermediates are
  deleted in `onDestroy` if they were never consumed (`pendingStaged`/`pendingCropped` fields).
* Errors are typed and shown as copy, never an exception: `image_too_large` (SAF read cap),
  `decode_failed` (both from existing providers), `crop_failed`, and — from §1.6 — `too_large`.
* No `READ_EXTERNAL_STORAGE`/`READ_MEDIA_IMAGES`: SAF grants the URI; the copy is app-private.
* `photoPath` is stored plain in the metadata (paths are not prose — `A_SCHEMA_DOMAIN` §1.1.5).

### 1.6 Storage — preferences-only store plus one media directory

**Decision:** `features/doodle/DoodleStore.kt` is the preferences-only pattern named in `AGENTS.md`
§4 and implemented by `features/beta/BetaStore.kt`. No table, no `VERSION` bump; the v7 migration
slot stays reserved for `B_SYNC_PAIRING` §3.1.

```kotlin
// <src>/features/doodle/DoodleStore.kt
class DoodleStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun items(): List<DoodleMeta>                 // newest first (createdAtMs desc, id asc)
    fun latest(): DoodleMeta?                     // the widget's source of truth
    fun byId(id: String): DoodleMeta?
    fun byHash(sha256: String): DoodleMeta?
    fun count(): Int
    fun totalBytes(): Long
    fun add(meta: DoodleMeta): Outcome<DoodleMeta>       // caps, duplicate id/hash rejected
    fun insertIfAbsent(meta: DoodleMeta): Boolean        // receiver path: true = new row written
    fun delete(id: String): Boolean                      // row + file (MediaFiles.delete)
    fun deleteAll(): Int                                 // every row + every file
    fun exportArray(): JSONArray                         // the export shape (§1.9)
    fun clearAll()                                       // preferences only (App wipe path)

    companion object {
        const val PREFS_NAME = "pairspace_canvas"
        const val KEY_ITEMS = "doodles.items"
    }
}
```

Stored shape (one JSON object, mirroring `BetaStore`'s `<module>.<key>` naming):

```json
{"items":[{"id":"…","kind":"DOODLE","createdAt":1730000000000,"senderId":"…",
           "sha256":"…","bytes":48213,"mime":"image/png","width":1024,"height":1024,
           "path":"/data/user/0/com.pairspace.app/files/doodles/…png"}]}
```

`DoodleMetaCodec` owns encode/decode and is **hand-written JSON** (build the string with
`StringBuilder`, parse with a small strict reader). It must not use `org.json`: the unit-test runtime
has no Android `org.json` implementation (the same limitation that made `SyncWire` hand-written in
`B_SYNC_PAIRING` §1.8), and this is the file that must be JVM-tested. `DoodleStore` persists exactly
one string under one key; a damaged item is **skipped**, never fatal, and a whole damaged store reads
as an empty list — the `BetaStore` tolerance rule. `exportArray()` (device-only path) may then build
the `JSONArray` the exporter wants on top of the decoded metas.

**Directory:** `MediaFiles.MediaKind` gains `DOODLE("doodles")`. Because `MediaFiles.ALL =
MediaKind.entries` and `dir()`/`copy()`/`delete()`/`totalBytes()` are kind-driven, this one enum
constant makes `filesDir/doodles` exist, get path-traversal-safe writes (`[A-Za-z0-9]{1,8}`
extension check), and count towards the storage row. File names come from `MediaFiles.copy`
(`media_<uuid>.<ext>`); the metadata row stores the absolute path.

Caps: `MAX_ITEMS = 500` (oldest pruned with its file on overflow, logged), `MAX_BYTES = 512 KiB` per
item, `MAX_DIM_PX = 1024`.

`App` additions (`<src>/App.kt`), mirroring `App.beta`:

```kotlin
val canvas: DoodleStore by lazy { DoodleStore(this) }
fun canvasExportArray(): JSONArray = runCatching { canvas.exportArray() }.getOrElse { JSONArray() }
```

### 1.7 Output encoding (normative)

| Kind | Codec | Rationale |
|---|---|---|
| `DOODLE` | **PNG** (`Bitmap.CompressFormat.PNG`, lossless) | line art with flat colours: lossless keeps edges crisp and the file is small |
| `PHOTO` | **WebP lossy q90** | a photo canvas dominates the byte budget; PNG would blow the 512 KiB cap |

Save pipeline (all on `App.io`, one ticket so a failure cannot leave a row without a file):

```text
bitmap = DoodleRenderer.render(doc, pixels = Doodle.exportSize(viewW, viewH, MAX_DIM_PX))   // ≤1024²
bytes  = compress(kind)                                       // PNG or WebP q90
while (bytes.size > MAX_BYTES && maxDim > 512) { maxDim /= 2; re-render; re-compress }
if (bytes.size > MAX_BYTES) → Outcome.Err("too_large", "This drawing is too large to save.")
path   = MediaFiles.copy(context, MediaKind.DOODLE, bytes, Doodle.fileExtension(kind))
sha    = sha256Hex(bytes)                                     // java.security.MessageDigest
meta   = Doodle.sanitize(DoodleMeta(id = Ids.newId(), …))
App.canvas.add(meta)   // on Err: MediaFiles.delete(path) and surface the message
```

`DoodleRenderer.render` draws background (photo or paper) then strokes at `targetPx`; it is the same
`DoodleRenderer.draw` the view uses, so WYSIWYG holds by construction. The bitmap is recycled in a
`finally`, and a background photo shorter than the canvas is centre-cropped in the renderer (never
stretched).

### 1.8 Privacy and app lock

* `DoodleActivity` is private and shows user-authored pixels: `ScreenCaptureGuard.install(this)` in
  `onResume`; `FLAG_SECURE` comes from `BaseActivity` only (lock on). No local flag, no bespoke
  screenshot copy.
* Doodles are never written outside `filesDir/doodles`; no `FileProvider`, no `MediaStore`, no
  external storage, no thumbnail cache (the widget decodes the PNG directly at a bounded size).
* One export path only (§1.9); the JSON carries the **path**, never the bytes — the same rule as
  `albums[].items[].path`.
* `App.wipeAllData()` removes the directory and the preferences file in the same change (§1.9), so
  "delete all local data" cannot leave a drawing behind.

### 1.9 Exact registry hooks (Export / Delete-All)

**`Repositories.exportData()`** — one new top-level key, placed with the other roadmap blocks just
before the `beta` block:

```kotlin
// -------------------------------------------------- v1.1: doodle canvas
// The export carries the metadata and the absolute path, never the bytes (same rule as albums).
root.put(
    "doodles",
    runCatching { App.instance.canvasExportArray() }.getOrElse { JSONArray() },
)
```

Exported shape:

```json
"doodles":[{"id":"…","kind":"PHOTO","createdAt":1730000000000,"senderId":"…",
            "sha256":"…","bytes":183224,"mime":"image/webp","width":1024,"height":1024,
            "path":"…/files/doodles/media_….webp"}]
```

**`App.wipeAllData()`** — two additions, in the existing order:

```kotlin
// after beta.clearAll()
runCatching { canvas.clearAll() }
    .onFailure { Logx.w("Wipe: could not clear the canvas preferences", it) }

// inside the files block, next to albums/capsules/postcards
File(filesDir, "doodles").deleteRecursively()
```

**Why both halves are required:** `clearAll()` alone would leave random PNG bytes on disk (a
drawing is the most personal artefact in the app), and the directory delete alone would leave five
hundred paths pointing at nothing in the export. The contract test in §5.4 pins both.

---

## 2. `LiveCanvasWidgetProvider`

### 2.1 Class contract

`<src>/features/widget/LiveCanvasWidgetProvider.kt` — a third `AppWidgetProvider`, built on exactly
the shape of the two existing providers (read them before writing a line):

* `onUpdate` keeps only ids the system associates with **this** component
  (`appWidgetIds.filter { it in managedIds(context, manager) }`) so a spoofed
  `EXTRA_APPWIDGET_IDS` cannot drive a foreign widget;
* `goAsync()` is taken and finished in a `finally`, and all work runs on `App.io`;
* every read is `runCatching`-guarded so a missing couple/doodle degrades to the placeholder;
* palette read via `ThemeManager.palette(app)` with `Palettes.light` as the documented fallback
  (RemoteViews cannot resolve `?attr/…`);
* `onEnabled` → `requestUpdate(context)`; `onAppWidgetOptionsChanged` repaints that one id with the
  matching size bucket; `onDeleted` cancels the instance's `PendingIntent` with `FLAG_NO_CREATE`;
* **A third provider and its `@JvmStatic fun requestUpdate(context)`** are the only additions
  `WidgetRefresh` needs (§2.7).

### 2.2 `res/xml/live_canvas_widget_info.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!--
  Live canvas widget (docs/design/H_WIDGET_WRAPPED.md §2). Home screen only: API 29+ has no
  keyguard widget host, so a keyguard category would declare a surface that never appears.
  updatePeriodMillis is 0 on purpose — the widget is provider-driven (WidgetRefresh.requestAll)
  and must never poll: every visible change comes from a doodle write, a delete, a wipe, an
  app-lock flip or a boot resync.
-->
<appwidget-provider xmlns:android="http://schemas.android.com/apk/res/android"
    android:minWidth="180dp"
    android:minHeight="180dp"
    android:targetCellWidth="2"
    android:targetCellHeight="2"
    android:updatePeriodMillis="0"
    android:initialLayout="@layout/widget_live_canvas"
    android:previewLayout="@layout/widget_live_canvas"
    android:description="@string/widget_canvas_description"
    android:resizeMode="horizontal|vertical"
    android:widgetCategory="home_screen" />
```

Notes for the implementer:

* `previewLayout` (API 31+) and no `previewImage`: the picker renders the real layout, so no bitmap
  asset enters `res/`.
* `updatePeriodMillis="0"` means "no periodic updates" to the platform. `WidgetDeepLinkTest`
  currently pins `>= 1_800_000`; §5.4 changes that pin to `0 || >= 1_800_000` **and** adds an
  assertion that exactly one widget-info file declares `0` and that its provider calls
  `WidgetRefresh`. `0` is strictly *less* polling than the old floor, so the pin is not weakened.
* `widgetCategory` is **`home_screen` only** — do not add `keyguard`, do not add
  `initialKeyguardLayout`. `WidgetKeyguardContractTest` keeps iterating only the two existing
  compact-layout info files; the canvas widget is deliberately outside that list (documented in §5.4).

### 2.3 Layouts (RemoteViews-legal only)

`res/layout/widget_live_canvas.xml` — the unlocked surface:

* root `LinearLayout` id `widget_canvas_root`, `background="@color/widget_bg"`, `padding="10dp"`,
  `clickable="true"`;
* `TextView` id `widget_canvas_title` (static label, `@color/widget_text_soft`, 11 sp, `maxLines=1`);
* `ImageView` id `widget_canvas_image`, `layout_width/height = match_parent`, `weight=1` (inside a
  weighted `FrameLayout`), `scaleType="centerCrop"`, `contentDescription="@string/widget_canvas"` —
  the **only** bitmap zone, filled with `setImageViewBitmap`;
* `TextView` id `widget_canvas_caption` (age or "Tap to doodle back", 11 sp, `maxLines=1`,
  `ellipsize="end"`);
* `TextView` id `widget_canvas_reply`, `minHeight="48dp"`, `gravity="center"`,
  `background="@color/widget_surface"` — the "tap to reply" zone.

`res/layout/widget_live_canvas_placeholder.xml` — **the locked / empty surface**:

* root `LinearLayout` id `widget_canvas_placeholder_root`, `@color/widget_bg`, `clickable="true"`;
* `TextView` id `widget_canvas_placeholder_title` = "Your space" cue (`@string/widget_locked_title`
  when locked, `@string/widget_canvas_empty` when there is no doodle);
* `TextView` id `widget_canvas_placeholder_body` = `@string/widget_private` when locked,
  `@string/widget_canvas_hint` otherwise;
* **no `ImageView` at all.** This is the structural enforcement of §2.5: the locked branch returns a
  layout in which attaching a bitmap is impossible, not merely discouraged.

Both layouts follow `C_UI_NAV` §3.5: only `LinearLayout`/`FrameLayout`/`TextView`/`ImageView`, no
custom view, no `<include>`/`<merge>`, no `?attr/` (unresolvable in the host), no `android:onClick`,
no style attribute, colours from the existing `widget_*` resources (no `values-night` entry needed —
runtime repaint uses the palette, exactly like the two existing providers), every clickable zone
`minHeight="48dp"`.

### 2.4 Render pipeline (bounded, no OOM)

```kotlin
// on App.io, per broadcast
val locked = runCatching { app.settings.appLockEnabled }.getOrDefault(false)
if (locked) {
    // HARD INVARIANT (§2.5): the placeholder is painted for every target and the store is never
    // touched — no latest(), no existence check, no decode. Return before anything else.
    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
    targets.forEach { id -> manager.updateAppWidget(id, placeholderViews(context, id, palette, locked = true)) }
    return@execute
}
val meta  = runCatching { app.canvas.latest() }.getOrNull()
val state = CanvasWidget.state(locked = false, hasDoodle = meta != null)   // pure
var bitmap: Bitmap? = null
try {
    val palette = runCatching { ThemeManager.palette(app) }.getOrDefault(Palettes.light)
    targets.forEach { id ->
        val options = manager.getAppWidgetOptions(id)                      // missing -> 0
        val edgePx  = CanvasWidget.bitmapEdgePx(
            widthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH),
            density = context.resources.displayMetrics.density,
        )
        // Decoded ONCE per update, at the largest edge any target needs; shared by all ids.
        if (state == CanvasWidgetState.READY && bitmap == null) {
            bitmap = meta?.filePath?.let { ImageDecode.sampled(it, edgePx) }   // may be null
        }
        manager.updateAppWidget(id, buildViews(context, id, meta, bitmap, palette, locked = false))
    }
} finally { bitmap?.recycle(); pending.finish() }
```

* **Bounded decode:** `ImageDecode.sampled(path, edge)` (`<src>/ui/ImageDecode.kt`) samples the PNG at
  `edge` px, so a 1024² file never becomes a 4 MB allocation on a small widget. `edge` is
  `CanvasWidget.bitmapEdgePx(widthDp, density)` = `(minWidthDp * density).roundToInt()` clamped to
  `128..512`, i.e. ≤ 512 × 512 × 4 B = 1 MiB worst case.
* **One bitmap per update**, recycled in `finally` after `updateAppWidget` returns (the
  `CoupleWidgetProvider` avatar pattern, which also documents why: RemoteViews copies the bitmap into
  the host process).
* **No URI path:** `setImageViewUri`/`content://` would need a provider readable by the launcher —
  forbidden (0→1 provider in this change is read-own-app only, and the widget test forbids a
  FileProvider reference in `features/widget`). Only `setImageViewBitmap`.
* **No `setChronometer`, no collection service, no service at all** (manifest pins 0 services).
* Caption: `widget_canvas_updated` = "Updated %1$s" with `TimeFmt.humanDay(meta.createdAtMs)`; the day
  is a date, which `C_UI_NAV` §3.4 explicitly allows while locked **only if the lock branch also
  renders it** — it does not, so the locked surface shows static copy only.
* Empty (no doodle, unlocked) → placeholder layout with `widget_canvas_empty` / `widget_canvas_hint`.
* Small host box (`WidgetSizeBucket.variantFor(...) == COMPACT`) → placeholder layout too: a
  text-only box is the existing contract for a small widget and avoids a 128 px bitmap in a 1×1 cell.

### 2.5 HARD INVARIANT — app lock never decodes, never attaches

> **Normative.** While the app lock is enabled (`App.settings.appLockEnabled == true`) the live
> canvas widget must render only the neutral placeholder layout. It must not read `DoodleStore` at
> all — not even an existence check — must not decode any bitmap, must not call
> `setImageViewBitmap` or `setImageViewUri`, and must not render a file path, an id, a sender name, a
> caption or a count. The neutral copy is `@string/widget_locked_title` ("Your space") plus
> `@string/widget_private` ("Private — open the app"), both static resources — never a prefix,
> substring or transformation of user data. This is the same rule as `WidgetRedaction`, extended to
> pixels.

Three independent things enforce it (defence in depth, each individually testable):

1. **Pure rule:** `WidgetRedaction.showsCanvasBitmap(locked: Boolean): Boolean = !locked`, next to
   `showsUserText`/`showsAvatar`. `WidgetRedactionTest` gets the two-line table
   (`true → false`, `false → true`).
2. **Code shape:** in `onUpdate`/`onAppWidgetOptionsChanged` the lock is read first and the locked
   branch paints the placeholder for every target and **returns before `app.canvas` is touched** —
   so the store read, the existence check and the decode are all after the guard. The pure state
   helper is deliberately defined so presence cannot change the locked answer
   (`CanvasWidget.state(locked = true, hasDoodle = …) == LOCKED` for both values). §5.4's static
   test asserts the guard precedes `app.canvas` **and** `ImageDecode.sampled` in source order (the
   `indexOf` technique `WidgetDeepLinkTest` already uses).
3. **Structure:** the placeholder layout has no `ImageView` (§2.3), so even a future edit that
   reaches the decode by mistake cannot paint it.

**Tests (agent H, must exist):**
* `WidgetRedactionTest` (existing class) — `showsCanvasBitmap(true) == false`,
  `showsCanvasBitmap(false) == true`;
* `CanvasWidgetTest` (new) — `CanvasWidget.state(locked = true, hasDoodle = true/​false) == LOCKED`
  (both cases — presence must not leak a count);
* static assertions in `WidgetDeepLinkTest` (new test method `live canvas widget is
  lock-safe`): the provider source contains `showsCanvasBitmap(`; the locked branch precedes both
  `canvas.latest()` and `ImageDecode.sampled`; `setImageViewBitmap` appears **after** that branch;
  the string `FileProvider`, `content://` and `setImageViewUri` never appear in
  `features/widget/*.kt`; `widget_live_canvas_placeholder.xml` contains no `<ImageView`.

### 2.6 Deep link — "tap to reply"

| Item | Value |
|---|---|
| Extra key | `DoodleActivity.EXTRA_OPEN` = `"extra_open"` (the app-wide extra name already used by `MainActivity`) |
| Extra value | `DoodleActivity.OPEN_DOODLE` = `"open_doodle"` |
| Target | `Intent(context, DoodleActivity::class.java)` with `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_CLEAR_TOP` |
| PendingIntent | `PendingIntent.getActivity(context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)` |
| Cancel on delete | same shape with `PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE`, then `.cancel()` |
| Slots | `SLOT_OPEN = 0` (whole card), `SLOT_REPLY = 1` (the reply zone) — one code per zone |

**No raw extras.** `putExtra(DoodleActivity.EXTRA_OPEN, DoodleActivity.OPEN_DOODLE)` — never a string
literal, because `WidgetDeepLinkTest.widget deep link extras and actions use shared constants` fails
on `putExtra("` in the widget sources.

**Request-code namespace (third provider).** The two existing providers split each widget id's
16-code block (`couple` 0–7, `days` 8–15). A third provider cannot share that block without aliasing,
so the canvas provider uses a **high base**:

```kotlin
// <src>/features/widget/WidgetRequestCodes.kt  (android-free, JVM-tested)
internal object WidgetRequestCodes {
    const val SLOTS_PER_PROVIDER = 16
    const val CANVAS_BASE = 8 * 1024 * 1024          // 8_388_608
    const val MAX_CANVAS_WIDGET_ID = 500_000         // keeps CANVAS_BASE + id*16 + slot inside Int

    /** Couple widget: id*16 + 0 + slot (slots 0..7) — unchanged, documented for the proof. */
    fun couple(widgetId: Int, slot: Int): Int
    /** Days widget: id*16 + 8 + slot — unchanged. */
    fun days(widgetId: Int, slot: Int): Int
    /** Canvas widget: CANVAS_BASE + id*16 + slot, or null when the id is out of range. */
    fun canvas(widgetId: Int, slot: Int): Int?
}
```

Proof pinned by `WidgetRequestCodesTest`: for `id in 0..9_999` the three families are pairwise
disjoint; `canvas()` is non-null and distinct for `id in 0..MAX_CANVAS_WIDGET_ID`; an id above
`MAX_CANVAS_WIDGET_ID` (or a negative id) returns `null` and the provider **skips** that zone's
PendingIntent (logged, no crash) — a host that hands out absurd ids must not corrupt another
provider's intents. The two existing providers are **not refactored** (no churn): their private
`requestCode` stays, and `WidgetRequestCodes.couple/days` exists only to express and test the
disjointness.

`DoodleActivity` handles the extra in `onCreate` and `onNewIntent` (both paths, like
`MainActivity.OPEN_EXPLORE`), and the whole card (slot 0) opens the same editor.

### 2.7 Refresh wiring — `WidgetRefresh` extension

```kotlin
// <src>/features/system/WidgetRefresh.kt
fun requestAll(context: Context) {
    requestDays(context)
    requestCouple(context)
    requestCanvas(context)          // NEW
}

/** Requests an update from the live canvas provider; a failure never blocks the others. */
fun requestCanvas(context: Context) {
    runCatching { LiveCanvasWidgetProvider.requestUpdate(context) }
        .onFailure { Logx.w("Could not refresh the live canvas widget", it) }
}
```

`LiveCanvasWidgetProvider.requestUpdate(context)` is `@JvmStatic` and sends a real
`ACTION_APPWIDGET_UPDATE` broadcast for this component only (identical to
`DaysTogetherWidgetProvider.requestUpdate`). `requestCouple`'s reflective call stays untouched —
the reflection exists only because that provider once landed later than `WidgetRefresh`.

Call sites after this change (every one of these must exist; the static test in §5.4 greps for them):

| Trigger | Path | Status |
|---|---|---|
| Doodle saved (`DoodleActivity`) | `WidgetRefresh.requestAll(this)` after the store write | **new** |
| Doodle deleted / cleared all | same | **new** |
| Sync apply wrote a canvas item (Phase 3) | `WidgetRefresh.requestAll(app)` as the last step of the applier | **contract for Phase 3**, §3.6 |
| App lock toggled in Settings | `requestAll(this)` on enable and on the authenticated disable | exists |
| Lock flip detected in `MainActivity.onResume` | `requestAll` | exists |
| Boot / time / package replace | `BootReceiver` | exists |
| `App.wipeAllData()` | `WidgetRefresh.requestAll(this)` | exists |
| Widget resize | provider's `onAppWidgetOptionsChanged` for that id | **new** |

No provider starts a timer or an alarm; `updatePeriodMillis = 0` removes the platform tick.

---

## 3. Sync payload — doodle/photo transfer on the existing encrypted channel

Phase 3 of `B_SYNC_PAIRING` is not implemented; this section defines the payload, the chunking
arithmetic and the receiver pipeline **now**, as pure code plus a contract, so the eventual wiring is
mechanical. Everything here rides the shipped primitives: `FrameCodec` (u32 length prefix, 64 KiB
cap, AAD `1|dir|seq`), `PairingCrypto` (AES-256-GCM session keys), `ReplayWindow`,
`SyncMerge` (LWW on `(lamport, tombstone, deviceId)`), `SyncEvent`, `SyncEnvelope` shape from
`B_SYNC_PAIRING` §6.2.

### 3.1 Event schema

One **metadata event** (persisted, merged, idempotent) and N **chunk frames** (transport-only):

```json
// entity "canvas.post", op "upsert", id = doodle id, deviceId = sender device
{"v":1,"id":"<uuid>","kind":"DOODLE","senderId":"<userId>","createdAt":1730000000000,
 "sha256":"<64 hex>","bytes":48213,"mime":"image/png","width":1024,"height":1024,"chunks":3}
```

```json
// transport DATA frame plaintext: 0x10 | utf8
{"v":1,"id":"<uuid>","index":0,"total":3,"sha256":"<64 hex>","data":"<base64 16 KiB>"}
```

Rules:

* `kind` ∈ `DOODLE|PHOTO`; `senderId` is a local user id (never a nickname — the receiver resolves
  the display label locally, the event carries no prose);
* **no file path crosses the wire** — the receiver derives its own absolute path;
* the metadata event is the only thing appended to the sync log; chunk frames are consumed by the
  transport and never persisted (a 512 KiB blob is not a row);
* a `canvas.post` tombstone (`deleted: true`) deletes the local row **and** the file, so an unpair or
  a partner-side delete wins by the normal LWW rules.

> **Literal note:** `"canvas.post"` is the name used throughout this note, but
> `domain/DoodlePayload.kt` already publishes `EVENT_ENTITY = "doodle.canvas"` on the branch. That
> literal wins (§8.2) — one constant, one spelling; nothing else in this section changes.

### 3.2 Caps and chunking arithmetic (derivation, not preference)

| Constraint | Source | Value |
|---|---|---|
| Encoded frame cap | `FrameCodec.MAX_FRAME_BYTES` | 64 KiB |
| DATA plaintext cap | `B_SYNC_PAIRING` §2.7 (`MAX_PAYLOAD_BYTES − HEADER − NONCE − TAG`) | 65,497 B |
| Whole-envelope cap | `B_SYNC_PAIRING` §2.7 | 60 KiB |
| Per-entity payload cap | `B_SYNC_PAIRING` §5.1 (`SyncEntities`) | **32 KiB** ← binding |
| Media cap after downscale | this design | **512 KiB** (`Doodle.MAX_BYTES`) |
| Chunk raw size | this design | **16 KiB** (`CanvasTransfer.CHUNK_RAW_BYTES`) |
| Chunk base64 size | 16,384 × 4/3 | 21,846 B |
| Chunk envelope | 21,846 + ~200 B keys | ≈ 22.1 KiB < 32 KiB ✓ |
| Max chunks | `ceil(524_288 / 16_384)` | **32** |

A 16 KiB raw chunk is the largest value that keeps the base64 chunk plus its JSON keys inside the
32 KiB per-entity cap with headroom, which is the strictest of the four caps. It also leaves the
envelope far below the 60 KiB one, so a chunk never needs envelope-level splitting.

Sender rule: if the encoded file is above `MAX_BYTES` after the §1.7 downscale ladder, the sender
**re-encodes** (`Doodle.requiresSyncReencode`) rather than sending a larger file; a file that is
still above the cap is rejected with a typed reason (`CanvasTransfer.validateOutgoing`) and the UI
says "This drawing is too large to send." — never a silent truncation.

### 3.3 `pairing/CanvasTransfer.kt` (pure, JVM-tested, lands now)

```kotlin
// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.pairing

object CanvasTransfer {
    const val CHUNK_RAW_BYTES = 16 * 1024
    const val MAX_CHUNKS = 32
    const val MAX_BYTES = 512 * 1024
    const val ENTITY = "canvas.post"
    const val OP_UPSERT = "upsert"
    const val OP_DELETE = "delete"

    data class Post(
        val id: String, val kind: String, val senderId: String, val createdAtMs: Long,
        val sha256: String, val bytes: Int, val mime: String, val width: Int, val height: Int,
        val chunks: Int,
    ) { fun payloadJson(): String; companion object { fun fromJson(raw: String): Post? } }

    data class Chunk(
        val id: String, val index: Int, val total: Int, val sha256: String, val data: String,
    ) { fun payloadJson(): String; fun bytes(): ByteArray?; companion object { fun fromJson(raw: String): Chunk? } }

    fun sha256Hex(bytes: ByteArray): String
    fun chunkCount(bytes: Int): Int
    fun slice(bytes: ByteArray, index: Int): ByteArray?           // null when out of range
    fun chunkOf(bytes: ByteArray, id: String, sha256: String, index: Int): Chunk?
    fun reassemble(chunks: List<Chunk>, expectedSha: String?, expectedBytes: Int): ByteArray?
    fun validateOutgoing(kind: String, bytes: Int, width: Int, height: Int): String?   // reason or null
    fun validateIncoming(post: Post): String?                    // caps + range + hash shape
    fun encodeEvent(post: Post, lamport: Long, deviceId: String): SyncEvent
    fun deleteEvent(id: String, lamport: Long, deviceId: String): SyncEvent
    fun isCanvasEntity(entity: String): Boolean                  // == ENTITY
}
```

Pinned behaviour (`CanvasTransferTest`): hex digest is lowercase 64 chars; `chunkCount(0)` is 0 and
`chunkCount(512 KiB)` is 32; slices of a random 300 KiB buffer reassemble byte-identically and in any
order; a missing/duplicated/out-of-range chunk yields `null`; a tampered chunk fails reassembly
against `expectedSha`; `validateIncoming` rejects `bytes > MAX_BYTES`, `chunks > MAX_CHUNKS`,
`chunks != chunkCount(bytes)`, a non-hex or wrong-length `sha256`, an unknown `kind`, and
`width/height > 1024`; `validateOutgoing` rejects the same caps before a socket is touched.

This file is the Phase-3 seam: it has no `android.*`, no `org.json` on the request path (it is
hand-written JSON like `SyncWire`, because the JVM test runtime cannot use Android's `org.json`), and
it can be written and tested in this wave without a transport.

### 3.4 Receiver pipeline (contract for the Phase-3 applier)

```text
on canvas.post:
 1  validateIncoming(post)                         > reject, count, log (no state change)
 2  if post.sha256 is already in DoodleStore       > no-op (idempotent), DO NOT refresh the widget
 3  reassemble chunks (transport buffer)           > null: request a re-send once, then drop
 4  recompute sha256 over the bytes                > mismatch: reject (content is not what was signed)
 5  bytes.size > MAX_BYTES                         > reject (receiver cap is independent of the sender)
 6  path = MediaFiles.copy(context, MediaKind.DOODLE, bytes, extension(post.mime))
 7  written = App.canvas.insertIfAbsent(meta)      > false: MediaFiles.delete(path) (another path won the race)
 8  if (written) WidgetRefresh.requestAll(app)      > AFTER the commit, only for a new row
 9  conflict: same id, different sha256            > SyncMerge LWW applies the winner; the loser file is
                                                     deleted and MergeResult.conflicts surfaces the pair
```

Idempotency is by **hash**, not by arrival order: a replayed metadata event, a retried chunk batch,
or the same event via both transports all converge on one row and one file. The `sha256` column is
the unique key the store checks (`DoodleStore.byHash`), so a byte-identical drawing from the partner
resolves to the existing row instead of a duplicate.

### 3.5 What Phase-3 sync wiring must provide (exact list)

1. **Schema:** `sync_events` (B §3.1) and `peers` (B §3.1, v7) — unchanged by this design; the
   `canvas.post` event rides the existing `entity` column, no new table and no new column.
2. **Allowlist:** `pairing/SyncEntities.kt` gains `"canvas.post"` with the §3.3 schema, the 32 KiB
   payload cap and `MAX_CHUNKS`; a batch containing a forbidden entity is still rejected wholesale.
3. **Producer:** `DoodleStore.add` is the only producer (`SyncAdapters.recordCanvasPost(event)` called
   inside the same write), so no UI code can forget to record a new drawing — the `GiftVault`
   single-producer rule.
4. **Transport:** `LanSyncLink`/`HttpSyncLink` must surface chunk frames: LAN sends each chunk as one
   `LanFrame.Data` (one `SyncEnvelope`-wrapped chunk per frame, §3.2); the HTTPS path posts **one or
   two chunks per request** so every encoded envelope stays under the 60 KiB cap (`2 × 22.1 KiB +
   metadata ≈ 45 KiB`; three would exceed it). `SyncWire` gains the chunk/POST codecs delegating to
   `CanvasTransfer`.
5. **Applier:** `SyncEngine.applyMerged` must call the §3.4 pipeline (it needs the transport's chunk
   buffer plus the Android media/store layer, so the applier lives in `features/…`/`pairing/` and is
   injected into the engine, keeping `SyncEngine` socket- and IO-free as B §5.5 requires).
6. **Cursors/status:** unchanged — cursors already cover any event; `last_sync_status` may report
   `error:canvas_too_large`.
7. **Gating:** no sync while the app lock is on and foreground-only (B §5.4) — a canvas sync must
   never wake the widget with private pixels behind a lock; the applier re-checks
   `app.settings.appLockEnabled` immediately before `WidgetRefresh.requestAll`.
8. **Tests when it lands:** `CanvasTransferTest` (this wave), `CanvasApplyTest` (JVM, fake store:
   idempotent by hash, re-entrant apply, cap rejection, conflict report) and one loopback
   `LanTransport` case that ships a 300 KiB payload in 19 chunks and verifies the byte-identical file.

### 3.6 Privacy notes for the sync path

* The bytes are app-private on both ends; the JSON export carries the path, never the blob.
* No caption/prose crosses: `canvas.post` carries ids, hashes, sizes, dimensions and a `kind` only,
  so there is nothing to redact at the lock surface.
* The 512 KiB cap is enforced **twice** (sender before the socket, receiver after reassembly), so a
  hostile peer cannot make the device write an unbounded file.
* A doodle received while the app lock is on is stored and *not* painted: the widget shows the
  placeholder and `requestAll` is gated (§3.5.7) — there is no code path from "new canvas row" to
  "visible pixels" that skips the lock check (§2.5).

---

## 4. Couple Wrapped

### 4.1 Files

| File | Layer | Responsibility |
|---|---|---|
| `<src>/domain/CoupleWrapped.kt` | pure | period rules, input model, aggregation, statistics, deterministic ordering, formatting helpers |
| `<src>/features/wrapped/WrappedCardRenderer.kt` | android | `Canvas`-only card visuals using `Palette` tokens |
| `<src>/features/wrapped/WrappedPoster.kt` | android | composes the cards into one 1080 × 1920 shareable PNG |
| `<src>/features/wrapped/WrappedActivity.kt` | android | screen: period chips, card preview, save/share, empty state |
| `<src>/features/share/ShareProvider.kt` | android | framework content provider for `ACTION_SEND` (§4.6) |
| `<src>/features/wrapped/WrappedSourcesLoader.kt` | android | **the only bridge** from DAO/store reads to the pure engine (§4.5); owns the `Context`-bound reads (`MoneyStore`, `ChoreStore`) |

### 4.2 `domain/CoupleWrapped.kt` — API

```kotlin
// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

enum class WrappedPeriodKind { MONTH, YEAR }

/** A closed local-date range: [start] and [endInclusive] are both inside the period. */
data class WrappedPeriod(
    val kind: WrappedPeriodKind,
    val start: LocalDate,
    val endInclusive: LocalDate,
) {
    init { require(!endInclusive.isBefore(start)) }
    val days: Int get() = endInclusive.toEpochDay().toInt() - start.toEpochDay().toInt() + 1
    val key: String get() = when (kind) {
        WrappedPeriodKind.MONTH -> String.format(Locale.ROOT, "%04d-%02d", start.year, start.monthValue)
        WrappedPeriodKind.YEAR -> String.format(Locale.ROOT, "%04d", start.year)
    }
}

/** One source row the engine needs, already date-bucketed by the caller's zone. */
data class WrappedPoint(val latitude: Double, val longitude: Double, val atMs: Long)

data class WrappedSources(
    val anniversary: LocalDate? = null,
    val checkInDays: Set<LocalDate> = emptySet(),
    val places: List<String> = emptyList(),
    val points: List<WrappedPoint> = emptyList(),
    val memoryDays: List<LocalDate> = emptyList(),
    val storyDays: List<LocalDate> = emptyList(),
    val moods: List<String> = emptyList(),
    val activities: List<String> = emptyList(),
    val expenses: List<WrappedExpense> = emptyList(),         // currency, amountMinor, date
    val choreWeeksDone: List<Long> = emptyList(),             // Monday-based week index
    val songDays: List<LocalDate> = emptyList(),
    val capsuleOpenedDays: List<LocalDate> = emptyList(),
    val albumPhotoDays: List<LocalDate> = emptyList(),
)

data class WrappedExpense(val currency: String, val amountMinor: Long, val date: LocalDate)

data class WrappedTag(val label: String, val count: Int)
data class WrappedMoney(val currency: String, val totalMinor: Long, val entries: Int)

data class WrappedStats(
    val period: WrappedPeriod,
    val daysTogether: Long?,          // null when no anniversary is set — never 0-as-unknown
    val daysInPeriod: Int,
    val checkInDays: Int,
    val longestCheckInStreak: Int,
    val finalCheckInStreak: Int,      // trailing run ending at the period's last day
    val placesCount: Int,
    val maxDistanceMeters: Double,    // 0.0 when fewer than two fixes; never NaN
    val memoriesCount: Int,
    val storiesCount: Int,
    val topMoods: List<WrappedTag>,        // ≤ 3, deterministic
    val topActivities: List<WrappedTag>,   // ≤ 3, deterministic
    val money: List<WrappedMoney>,         // sorted by currency code
    val choresCompleted: Int,
    val songsCount: Int,
    val capsulesOpened: Int,
    val albumPhotos: Int,
) {
    val isEmpty: Boolean            // every count 0 and no days together
    val isSparse: Boolean           // fewer than MIN_DAYS_WITH_DATA distinct recorded days
}

object CoupleWrapped {
    const val TOP_TAGS = 3
    const val MIN_DAYS_WITH_DATA = 7
    const val MIN_MONTH_FOR_YEAR_CARD = 1
    const val MAX_POINTS = 5_000
    const val MAX_TAG_LABEL = 16
    const val TIE_BREAK_ORDER = "label"

    // ---- periods -------------------------------------------------------------
    fun monthOf(date: LocalDate): WrappedPeriod            // 1st .. lengthOfMonth (leap-safe)
    fun yearOf(date: LocalDate): WrappedPeriod             // 1 Jan .. 31 Dec
    fun yearToDate(today: LocalDate): WrappedPeriod         // 1 Jan .. today
    fun previousMonth(today: LocalDate): WrappedPeriod
    fun previousYear(today: LocalDate): WrappedPeriod
    fun contains(period: WrappedPeriod, date: LocalDate): Boolean
    /** The period with `endInclusive` capped at [today]; `null` when the whole period is in the future. */
    fun clampToToday(period: WrappedPeriod, today: LocalDate): WrappedPeriod?

    // ---- aggregation ---------------------------------------------------------
    fun compute(period: WrappedPeriod, sources: WrappedSources): WrappedStats
    fun streaks(days: Set<LocalDate>, period: WrappedPeriod): Pair<Int, Int>  // longest, final
    fun topTags(values: List<String>, limit: Int = TOP_TAGS): List<WrappedTag>
    fun maxDistanceMeters(points: List<WrappedPoint>, period: WrappedPeriod): Double
    fun moneyTotals(expenses: List<WrappedExpense>, period: WrappedPeriod): List<WrappedMoney>
    fun moodLabel(raw: String): String                     // "love" -> "Love", unknown -> "Shared"
    fun activityLabel(raw: String): String                 // delegates to ActivityLabel.label
    fun saturatingAdd(a: Long, b: Long): Long              // minor-unit sums never wrap
}
```

### 4.3 Period rules (normative)

1. `monthOf` uses `YearMonth.of(year, month)`: `start = ym.atDay(1)`,
   `endInclusive = ym.atEndOfMonth()`. **Leap years:** February 2024 ends on the 29th, 2026 on the
   28th — because `atEndOfMonth()` derives from the calendar, not from arithmetic on days.
2. `yearOf` is `1 Jan .. 31 Dec`; `yearToDate(today)` is `1 Jan .. today` (never an empty range:
   on 1 January it is a single day). Both are `kind = YEAR`, so the card copy reads "2026 so far"
   when `endInclusive < 31 Dec`.
3. `previousMonth(2026-01-15)` = December 2025 (year rollover); `previousYear` = 2025.
4. `clampToToday(period, today)` caps `endInclusive` at `today` (the year-to-date shape) and returns
   **`null`** when the whole period starts in the future. The UI only offers past/current periods, so
   the null case is a defensive branch: it renders the empty state, never a fabricated zero card and
   never a negative day count. `compute` therefore always receives a period that contains at least
   one real day.
5. **Timezone:** every date is a `LocalDate` produced by the caller with the system zone
   (`TimeFmt.toDate`/`today`); the engine never touches an instant. A DST change can therefore never
   shift a day bucket inside the engine (same rule as `Pomodoro.dayOf` and `CapsuleLock`).
6. `key` is used for the export file name only (`2026-11`, `2026`); the display label is built by the
   UI with `DateTimeFormatter.ofPattern("LLLL yyyy", locale)` so month names are locale-correct.

### 4.4 Statistics rules (normative; each has a test)

| Field | Rule |
|---|---|
| `daysTogether` | `Days.together(anniversary, period.endInclusive)`; `null` when no anniversary (never `0`). Uses the existing inclusive day count, so the anniversary day is day 1. |
| `daysInPeriod` | `period.days` (1 for a single day, 31/30/29/28 for months, 365/366 for years). |
| `checkInDays` | size of `sources.checkInDays ∩ period`. |
| `longestCheckInStreak` / final streak | `streaks(...)` walks `start..endInclusive`, counts consecutive days present in the set, returns `(longest, trailing at period end)`. A missing day breaks the run; a duplicated day is impossible (a `Set`). |
| `placesCount` | `sources.places.size` (distinct place rows; the caller passes names, the count is the stat). |
| `maxDistanceMeters` | fixes filtered to the period and sorted by `atMs` ascending; `0.0` for fewer than 2; otherwise the greatest `Geo.distanceMeters(first, p)` over `p` (a documented "radius from the first fix of the period" definition, O(n) and deterministic). `NaN`/infinite inputs are skipped, so the result is always finite ≥ 0. |
| `memoriesCount` / `storiesCount` / `songsCount` / `albumPhotos` | size of the corresponding day list `∩ period`. |
| `capsulesOpened` | `capsuleOpenedDays ∩ period` (opened is write-once, so the date is stable). |
| `topMoods` | `checkInDays`' values → `moodLabel`; histogram; sorted **count desc, then label asc (`Locale.ROOT`)**, first `TOP_TAGS`. Ties are therefore stable across devices and runs. |
| `topActivities` | `sources.activities` (from the guarded `locations.activity` column) mapped through `ActivityLabel.label`; same ordering rule. `UNKNOWN` is counted but labelled "Unknown" — never guessed as "Resting". |
| `money` | expenses `∩ period`, grouped by uppercased ISO code, summed with `saturatingAdd`, `entries` = count; sorted by currency code ascending. A corrupt currency falls back to `ExpenseSplit.normalize` (unknown → the raw uppercased code, never blank). |
| `choresCompleted` | `choreWeeksDone.count { it in ChoreRotation.weekIndex(period.start)..ChoreRotation.weekIndex(period.endInclusive) }` (chores persist a Monday week index, not a date — this is the honest mapping and is documented). |
| `isEmpty` | `daysTogether == null && ` every count is 0. |
| `isSparse` | `distinct record days < MIN_DAYS_WITH_DATA`; drives the "not enough history yet" footnote. |

**Empty and single-month behaviour (normative, copy in §4.8):**

* *Empty app* (no couple, no records): `isEmpty = true`; the screen shows `ui.empty(...)` plus one
  primary action ("Start a doodle" → `DoodleActivity`), never a zero-filled card, never a division by
  zero, never a percentage of nothing.
* *Single month of data* (the common case: the app was installed this month): nothing is compared to
  a previous period — this design never renders deltas or "vs last month", so a missing previous
  month cannot produce a misleading "+∞%"/"−100%". `isSparse` adds the footnote
  `wrapped_sparse_note` on the stats and money cards.
* *Year card in its first month*: valid (`yearToDate`), `isSparse` true, `MIN_MONTH_FOR_YEAR_CARD`
  guards the cover copy ("2026 so far").
* *Missing tables or stores* (`pairspace_beta` absent, no `albums` rows, zeros everywhere): the
  loader `WrappedSourcesLoader` wraps **each** source in `runCatching` and substitutes an empty
  list/set (§4.5), so the engine always has a well-formed input.

### 4.5 `features/wrapped/WrappedSourcesLoader.kt` — the only data bridge

The bridge lives in the feature package, not in `data/Repositories.kt`, for two concrete reasons:
the money and chores stores are `Context`-bound singletons that the screens own
(`ExpensesActivity`/`ChoresActivity` construct `MoneyStore(this)`/`ChoreStore(this)`; `App` holds
neither), and keeping the loader out of `Repositories` means agent G never edits the same file as
agent F (§6.3). Screens still never touch a DAO directly: the loader is the one place that reads.

```kotlin
// <src>/features/wrapped/WrappedSourcesLoader.kt
class WrappedSourcesLoader(private val context: Context) {
    private val app = context.applicationContext as App
    private val money = MoneyStore(context)
    private val chores = ChoreStore(context)

    fun load(): WrappedSources = runCatching { build() }
        .getOrElse { WrappedSources() }        // every source is independently guarded

    private fun build(): WrappedSources = with(app.repos) {
        WrappedSources(
            anniversary = runCatching { currentCouple() }.getOrNull()?.anniversary,
            checkInDays = runCatching { checkIns.all(10_000) }.getOrDefault(emptyList())
                .map { it.date }.toSet(),
            places = runCatching { places.list() }.getOrDefault(emptyList()).map { it.name },
            points = runCatching { locations.history(5_000) }.getOrDefault(emptyList())
                .map { WrappedPoint(it.latitude, it.longitude, it.createdAt) },
            memoryDays = runCatching { memories.list(1_000) }.getOrDefault(emptyList()).map { it.date },
            storyDays = runCatching { stories.all() }.getOrDefault(emptyList())
                .map { TimeFmt.toDate(it.createdAt) },
            moods = runCatching { checkIns.all(10_000) }.getOrDefault(emptyList()).map { it.value },
            activities = runCatching { locations.activitiesById(5_000) }.getOrDefault(emptyMap())
                .values.toList(),
            expenses = runCatching { money.expenses() }.getOrDefault(emptyList())
                .map { WrappedExpense(it.currency, it.amountMinor, it.date) },
            choreWeeksDone = runCatching { chores.chores() }.getOrDefault(emptyList())
                .mapNotNull { it.lastDoneWeek },
            songDays = runCatching { songStore.all(2_000) }.getOrDefault(emptyList()).map { it.date },
            capsuleOpenedDays = runCatching { capsuleStore.all(1_000) }.getOrDefault(emptyList())
                .mapNotNull { it.openedAtMs?.let(TimeFmt::toDate) },
            albumPhotoDays = runCatching { albumStore.itemsByAlbum(2_000) }.getOrDefault(emptyMap())
                .values.flatten().mapNotNull { it.takenDay ?: TimeFmt.toDate(it.createdAt) },
        )
    }
}
```

`load()` runs on `App.io` (it allocates lists and decrypts every check-in value); the DAOs get **no**
new methods (every list is already capped and the engine filters by date). `checkIns.all()` returns
`value` decrypted (`FieldCipher`) — the engine receives plaintext in memory only, and the export is
unaffected because moods are aggregated, never exported as a new key. `WrappedActivity` constructs
`WrappedSourcesLoader(this)` in `onCreate` and calls `load()` inside `runIo` on every period change.

### 4.6 Card renderer and PNG export

**Cards** (pure construction, android rendering):

```kotlin
enum class WrappedCardKind { COVER, STATS, PLACES, MOMENTS, MONEY }

/** Already-localised strings, so card construction stays pure and JVM-testable. */
data class WrappedStrings(
    val title: String, val periodLabel: String, val daysTogetherLabel: String,
    val statLabels: Map<String, String>, val placesTitle: String, val momentsTitle: String,
    val moneyTitle: String, val sparseNote: String, val footer: String,
)

data class WrappedCard(val kind: WrappedCardKind, val title: String, val stats: List<Pair<String, String>>,
                       val tags: List<String>, val lines: List<String>)

object CoupleWrappedCards {       // pure, same file: domain/CoupleWrapped.kt (one card model, one file)
    fun cards(stats: WrappedStats, strings: WrappedStrings): List<WrappedCard>
    // fixed order: COVER, STATS, PLACES, MOMENTS, MONEY
    // a card whose values are all zero is omitted, except COVER (which then states the empty case)
}
```

**Renderer:** `WrappedCardRenderer(context, palette).render(card, widthPx = 1080, heightPx = 1920)`
draws with `Canvas` primitives only:

* background `palette.background`; the cover block uses `palette.heroStart → palette.heroEnd` linear
  gradient with `palette.onHero` text (the `Colorful.gradientCard` identity, drawn by hand);
* section titles in `palette.ink`, body in `palette.inkSoft`, meta in `palette.inkFaint`, accents
  cycling `primary/accent2/accent3/accent4/success` per card kind — palette tokens only, both modes
  correct by construction (the renderer takes the live `Palette`);
* stat blocks are rounded rects filled with `accent` at a documented alpha (the `Colorful.statPill`
  recipe), value above caption;
* tag chips are pill rects; long lists are clamped to the first 5 with a "+N more" line so a card can
  never overflow its height;
* **locale-safe formatting:** integers via `NumberFormat.getIntegerInstance(locale)`, dates via
  `DateTimeFormatter.ofPattern("LLLL yyyy", locale)`; **money via `ExpenseSplit.formatMinor(minor,
  currency)`** — the existing, documented, currency-correct formatter (it derives the fraction digits
  from the ISO code, so ¥ stays 0/2-digit correct and no locale-invented currency symbol appears).
  The renderer never concatenates a currency symbol by hand.
* no bitmap assets, no `drawText` over unmeasured width (every string is `measureText`-clamped with an
  ellipsis), no allocation per frame beyond the strings.
* Rendering happens on `App.io`; the bitmap is recycled after `compress`.

**Poster:** `WrappedPoster.render(stats, strings, palette, locale, width = 1080, height = 1920)` stacks
COVER + STATS + MONEY (+ a MOMENTS footer strip) into one PNG for sharing; per-card export
("Save this card") is the same renderer at card height.

### 4.7 `ShareProvider` and `ACTION_SEND`

AndroidX `FileProvider` is unavailable (no dependencies), so a ~110-line framework provider
implements the same contract:

```kotlin
// <src>/features/share/ShareProvider.kt
class ShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String = "image/png"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor   // mode must be "r"
    override fun query(uri: Uri, projection: Array<out String>?, …): Cursor   // DISPLAY_NAME + SIZE
    override fun insert/delete/update(...) = throw UnsupportedOperationException()
    companion object {
        const val AUTHORITY_SUFFIX = ".share"
        fun uriFor(context: Context, file: File): Uri        // content://<applicationId>.share/wrapped/<name>
        fun cacheDir(context: Context): File                 // cacheDir/wrapped, created on demand
    }
}
```

* Manifest: `android:exported="false"`, `android:grantUriPermissions="true"`,
  `android:authorities="${applicationId}.share"`. No `path-permission`, no write permission.
* **Path allowlist:** the requested path is resolved and canonicalised, then required to start with
  `cacheDir/wrapped/`; anything else (including `..` traversal) throws `FileNotFoundException`. Only
  `MODE_READ_ONLY` is accepted.
* **Lifecycle:** `WrappedActivity` renders to `cacheDir/wrapped/poster-<periodKey>.png` (previous
  exports of the same period are deleted first, so the directory stays small), then
  `startActivity(Intent.createChooser(send, …))` with
  `Intent.ACTION_SEND`, `type = "image/png"`, `EXTRA_STREAM = uri`,
  `addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)`. An `ActivityNotFoundException` shows
  `wrapped_share_unavailable` and deletes the file.
* **Wipe:** `cacheDir/wrapped` is already removed by the existing
  `cacheDir.listFiles()?.forEach { it.deleteRecursively() }` step in `App.wipeAllData()`; the design
  adds no new filesDir directory and adds no new wipe line (documented here so nobody "adds" one and
  breaks the pinned wipe body).
* **No permission** is needed for either half (`ACTION_SEND` + a read grant).

### 4.8 `WrappedActivity` — screen

`BaseActivity`, private, `ScreenCaptureGuard.install(this)`, `ui = Ui(this, palette)`.

| Zone | Content |
|---|---|
| Top bar | `ui.topBar(getString(R.string.wrapped_title)) { finish() }` |
| Period chips | `This month` / `Last month` / `This year` / `Last year` — `ui.chip`, selected index saved (`wrapped_period_index`) |
| Hero | one `Colorful.gradientCard` with the period label and `daysTogether` (or `wrapped_no_anniversary`) |
| Cards | one `ui.card` per `WrappedCard`: stat pills via `Colorful.statPill`, tags via `Colorful.badge`, money rows via `ExpenseSplit.formatMinor` |
| Primary action | `ui.submitButton` "Save image" → render + `ACTION_SEND` |
| Secondary | `ui.secondaryButton` "Start a doodle" → `DoodleActivity` (the friendly cross-feature jump **through** the hub rule does not apply: this is a leaf action, not a hub) |
| Empty | `ui.empty(getString(R.string.wrapped_empty))` + the doodle action; "Save image" disabled |
| Sparse | `wrapped_sparse_note` footnote under the stats card |
| State | `wrapped_period_index`, `wrapped_scroll`; all reads on `runIo`, render on `runIo` |

The screen never renders `isEmpty` as zeros, never shows a negative count, and never formats a
missing date as 1970 (there is no date on the card that can be missing: the period label is derived
from the selected period, not from data).

### 4.9 Copy table (the decisions reviewers check)

| Key | Copy |
|---|---|
| `wrapped_empty` | "Nothing to wrap yet. Draw something, check in, and come back at the end of the month." |
| `wrapped_sparse_note` | "A short history so far — the cards fill in as you use the app." |
| `wrapped_no_anniversary` | "Add your anniversary to count the days together." |
| `wrapped_days_together` | "%1$d days together" / `_one` "%1$d day together" (plural-aware `getString`) |
| `wrapped_days_together_none` | "Days together —" (no number, no 1970) |
| `wrapped_period_month` | "%1$s" (formatted month + year) |
| `wrapped_period_year_so_far` | "%1$s so far" |
| `wrapped_share_unavailable` | "No app on this phone can share the image." |

---

## 5. Wiring

### 5.1 Hub tiles (12 → 14)

`RoadmapHubActivity` keeps four groups and the 4-tiles-per-group cap; the two new destinations are
appended to the groups that still have room:

| Group | Accent | Before | After |
|---|---|---|---|
| Home & rituals | `accent4` | Recipes, Gifts, Capsules, Song (4) | unchanged (full) |
| **Play** | `accent3` | Watch party, Co-working, Pet (3) | **+ Doodle** (4) |
| Connection | `accent2` | Repair, Pairing, Peers (3) | unchanged |
| **Media** | `heroEnd` | Albums, Postcards (2) | **+ Couple Wrapped** (3) |

Tiles follow the existing `private fun playTiles()/mediaTiles()` shape exactly (`Tile(title,
subtitle, glyph, id, open)`), glyphs `"✏"` and `"🎞"`, ids `TILE_DOODLE = "doodle"` and
`TILE_WRAPPED = "wrapped"` (persisted state only, never an intent). Copy comes from the owning
feature's strings (`doodle_title`/`doodle_subtitle`, `wrapped_title`/`wrapped_subtitle`) — the hub
never re-authors a feature's subtitle.

### 5.2 Manifest delta (exact)

```xml
<!-- v1.1 power upgrades — see docs/design/H_WIDGET_WRAPPED.md. Both private: no intent filter,
     no URI scheme, no launcher entry. -->
<activity android:name=".features.doodle.DoodleActivity" android:exported="false" />
<activity android:name=".features.wrapped.WrappedActivity" android:exported="false" />

<!-- Third app widget: exported solely so the platform discovers it through APPWIDGET_UPDATE. -->
<receiver
    android:name=".features.widget.LiveCanvasWidgetProvider"
    android:exported="true"
    android:label="@string/widget_canvas">
    <intent-filter>
        <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
    </intent-filter>
    <meta-data
        android:name="android.appwidget.provider"
        android:resource="@xml/live_canvas_widget_info" />
</receiver>

<!-- Read-only share endpoint for the Wrapped PNG. Not exported; grants one read URI per share. -->
<provider
    android:name=".features.share.ShareProvider"
    android:authorities="${applicationId}.share"
    android:exported="false"
    android:grantUriPermissions="true" />
```

No `<uses-permission>` change, no `<uses-feature>`, no `<service>`, no intent filter on either
activity.

### 5.3 Strings plan

| File | Prefix | Contents |
|---|---|---|
| `res/values/strings_doodle.xml` **new** | `doodle_` | title/subtitle, canvas hint, brush names (8), width labels (`Fine`/`Medium`/`Bold`), background labels (`Paper`/`None`), Undo/Clear/Save/Delete, add-photo/remove-photo, empty, toasts (`doodle_saved`, `doodle_deleted`, `doodle_too_large`, `doodle_crop_failed`), delete confirm pair, `doodle_canvas_full` |
| `res/values/strings_wrapped.xml` **new** | `wrapped_` | §4.9 plus section titles (`wrapped_card_cover/stats/places/moments/money`) and stat captions (check-ins, places, memories, stories, songs, chores, capsules, photos) |
| `res/values/strings.xml` **edit** | `widget_` | `widget_canvas` ("Live canvas"), `widget_canvas_description`, `widget_canvas_title` ("Latest doodle"), `widget_canvas_caption` ("Tap to doodle back"), `widget_canvas_reply` ("Doodle back"), `widget_canvas_empty` ("No doodle yet"), `widget_canvas_hint` ("Draw something for the other phone"), `widget_canvas_updated` ("Updated %1$s"), plus the two neutral labels this wave needs anyway: `widget_locked_title` ("Your space") and `widget_action_explore` ("Explore"). Those two currently exist only as `LOCKED_TITLE`/`EXPLORE_LABEL` constants inside `CoupleWidgetProvider`; adding the resources is required for §2.5 copy (the canvas placeholder must resolve them), and dropping the duplicate constants from the couple provider is an **optional** tidy-up that changes no pin — do it only if the diff stays mechanical |

Rules: every `%1$d`/`%1$s` goes through a plural-aware `getString`/`getQuantityString`; no new
`values-night` colour; no duplicate resource name (the `doodle_`/`wrapped_` prefixes are new to the
`values/` set, which currently uses `hub_`, `recipes_`, `gifts_`, `watch_`, `cowork_`, `pet_`,
`repair_`, `albums_`/`capsule_`/`song_`/`postcard_` as `rm_*`, `pair_`, `peers_`, `widget_`, `crop_`,
`home_`, `settings_`, `rm_`).

### 5.4 Contract-test deltas (exact pins, before → after)

| Test class | Pin | Before | After |
|---|---|---|---|
| `ManifestContractTest` | permission count/set | 10 / the documented set | **unchanged** (10) |
| | activity count + `expectedActivities` | 46 | **48** (+`features.doodle.DoodleActivity`, +`features.wrapped.WrappedActivity`) |
| | receiver count / map | 5 (`expectedReceivers`) | **6** (+`"features.widget.LiveCanvasWidgetProvider" to true`) |
| | widget receivers | `endsWith("WidgetProvider")` = 2, exact set of 2 | **3**, exact set of 3 |
| | providers | `assertEquals(0, getElementsByTagName("provider").length)` | **1**, and assert it is `exported="false"` with `grantUriPermissions="true"` and an authority ending in `.share` |
| | exported components | only launcher + the two widget receivers | unchanged rule, now three widget receivers |
| `RoadmapNavContractTest` | hub tiles | 12 | **14** (`playTiles` 4, `mediaTiles` 3; still one Intent per tile, no duplicate target, no self-link) |
| | roadmap manifest block | 13 activities | **15** (the prefix filter list gains `.features.doodle.` and `.features.wrapped.`) |
| | counts | 46 / 10 / 5 / 0 / 0 | **48 / 10 / 6 / 0 / 1** |
| `WidgetDeepLinkTest` | widget receivers | exactly 2 | **3** |
| | widget info resources | 2 distinct | **3 distinct** |
| | `updatePeriodMillis` | `period >= 1_800_000` for every widget | `period == 0L || period >= 1_800_000L`, **plus** a new assertion that exactly one info file declares `0`, that it is `live_canvas_widget_info`, and that `WidgetRefresh` contains `requestCanvas(` |
| | new method `live canvas widget is lock-safe` | — | §2.5 items 2/3 (source-order guard, no `FileProvider`/`content://`/`setImageViewUri`, placeholder layout has no `ImageView`) |
| `WidgetKeyguardContractTest` | the two compact-layout files | unchanged | **unchanged by design** — the canvas widget is `home_screen` only and is deliberately not added to this test's file lists; the note in the file must say so |
| `WidgetRedactionTest` | new cases | — | `showsCanvasBitmap(true) == false`, `showsCanvasBitmap(false) == true` |
| `ExportDeleteContractTest` | export keys | 33 | **34** (+`"doodles"`) |
| | table list / version | 34 tables, `VERSION = 6` | **unchanged** (prefs-only store; assert `TABLES` still 34 and version still 6 so nobody "fixes" it) |
| | new test `canvas store is exported and wiped` | — | `exportData()` has a `doodles` block calling `App.instance.canvasExportArray()` inside `runCatching`; `App.wipeAllData()` contains `canvas.clearAll()` and `File(filesDir, "doodles").deleteRecursively()`; `DoodleStore` declares `PREFS_NAME = "pairspace_canvas"` and `fun clearAll()` |
| | wipe media directories | `albums`, `capsules`, `postcards` | **+ `doodles`** in the same loop |
| `Phase1SchemaContractTest`, `ExportDeleteGapTest` | — | unchanged | **unchanged** (no schema change) |
| `SecurityFixContractTest`, `NetworkPolicyTest`, `NoTrackingSdkTest` | — | unchanged | **unchanged** (no new permission, no network config, no SDK) |

The hard invariant of §2.5 is pinned **inside the existing `WidgetDeepLinkTest`** as one new method,
`live canvas widget is lock-safe` — that class already reads every `features/widget/*.kt` source and
the widget-info XML, so a second class would duplicate its file discovery. No new contract class is
added for the widget. The method asserts: the placeholder layout has no `<ImageView`; the provider
source calls `WidgetRedaction.showsCanvasBitmap(` and reaches neither `canvas.latest()` nor
`ImageDecode.sampled` before the locked branch; `DoodleActivity` installs `ScreenCaptureGuard` and
never mentions `FLAG_SECURE`; `MediaFiles` keeps the bytes under `filesDir/doodles`.

### 5.5 Documentation deltas (same change)

* `PROJECT_INDEX.md`: §1 rows for `Doodle canvas` and `Couple Wrapped`, the widget row gains the third
  provider, §3 counts (48 activities / 6 receivers / 1 provider / 3 widget info files), the export
  count (34 keys) and the media directory list; §4's suite count is re-derived from the run.
* `PROJECT_INDEX.md` §6: the two surfaces are **implemented** in `1.0.x`+ after this wave; the
  still-open list keeps remote content sync, `peers`, keyguard host and watch-party/co-working
  real-time sharing, and gains nothing new (canvas sync is Phase 3 of `B_SYNC_PAIRING` and must stay
  described as open).
* `CHANGELOG.md`: one entry per screen plus one for the widget and one for the export key.
* `NOTICE`/`LICENSE`: unchanged — no new third-party asset (all visuals are `Canvas` primitives and
  string glyphs).
* `docs/design/B_SYNC_PAIRING.md`: append one line to §5.1's entity matrix pointing at §3 of this note
  for `canvas.post` (a cross-reference, not a rewrite).

### 5.6 Exact test list for agent H

New pure classes (all JVM, no Android runtime):

| # | Class | Pins (count) |
|---|---|---|
| 1 | `DoodleDocumentTest` | add/commit/clear/undo/redo invariants, redo cleared by a new stroke, `UNDO_DEPTH` cap, `MAX_STROKES` stop, `appendPoint` gap + point cap, draft codec round-trip + malformed decode → empty (~14) |
| 2 | `DoodleRulesTest` | `clampPoint`, colour/width normalisation, `exportSize`/`fitScale` (never upscale, ≤1024, aspect kept), `isWithinCap`, `requiresSyncReencode`, mime/extension, `validateForSync`, `sanitize`, content-palette bounds (~11) |
| 3 | `DoodleMetaCodecTest` | encode/decode list, damaged item skipped, empty store, stable ordering, path preserved (~6) |
| 4 | `CanvasWidgetTest` | `CanvasWidget.state` truth table (locked wins over presence), `bitmapEdgePx` clamps 128..512 + monotonic (~7) |
| 5 | `WidgetRequestCodesTest` | three families pairwise disjoint for ids 0..9_999, `canvas()` null above `MAX_CANVAS_WIDGET_ID` and for negatives, no Int overflow (~5) |
| 6 | `CanvasTransferTest` | sha256 shape, `chunkCount` (0, 1, 32, over-cap), slice/reassemble in any order, dup/missing/out-of-range → null, tampered chunk fails the hash, `validateIncoming`/`validateOutgoing` caps, `encodeEvent`/`deleteEvent` shape, b64 size ≤ 32 KiB envelope budget (~12) |
| 7 | `CoupleWrappedPeriodTest` | `monthOf` incl. Feb 29/28, `yearOf`, `yearToDate` on 1 Jan, previous month/year rollover, `clampToToday` future period, `days`, `key` (~10) |
| 8 | `CoupleWrappedTest` | empty app, single-month, deterministic `topTags` (count desc/label asc), `streaks` (longest + final), `maxDistanceMeters` (0/1/2 points, NaN skipped), money grouping + `saturatingAdd`, chore week mapping, missing sources, `isSparse` (~16) |
| 9 | `WrappedCardsTest` | fixed card order, zero cards omitted except COVER, empty copy selection, tag clamping, money rows per currency (~6) |

Updated existing classes — all six are **H's sole write scope** (§6.3), no pin weakened to a range,
each is an exact new value:

| Class | Change |
|---|---|
| `ManifestContractTest` | 48 activities, 6 receivers, 1 provider, three widget receivers |
| `RoadmapNavContractTest` | 14 tiles, 15 roadmap activities, counts 48/10/6/0/1 |
| `WidgetDeepLinkTest` | 3 receivers/info files, `updatePeriodMillis` 0 allowance + the new lock-safety method |
| `ExportDeleteContractTest` | 34 export keys, `doodles` in the wiped directories, canvas-store test |
| `WidgetRedactionTest` | `showsCanvasBitmap` cases |
| `Phase1SchemaContractTest` / `ExportDeleteGapTest` | untouched — assert they still pass (34 tables, `VERSION = 6`) |

Gate for H: `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` (the `src/build.ps1`
sequence), emulator smoke of hub → Doodle → save → widget appears → lock the app → widget shows the
placeholder → Wrapped → share sheet, and `adb logcat -b crash` empty. The suite count and class count
in `PROJECT_INDEX.md` §4 and `D_INTEGRATION_AUDIT` §1 are then written from the actual run.

---

## 6. Task breakdown, file ownership and ordering

### 6.1 Agent F — doodle canvas + live canvas widget

| # | Task | Files (exclusive writer) | Depends on |
|---|---|---|---|
| F1 | `domain/Doodle.kt` + `DoodleDocumentTest`/`DoodleRulesTest` (pure first; no Android imports; SPDX header) | `domain/Doodle.kt`, `DoodleDocumentTest`, `DoodleRulesTest` | — |
| F2 | `MediaFiles.MediaKind.DOODLE` + `App.canvas`/`canvasExportArray()` + the two hooks of §1.9 | `features/media/MediaFiles.kt`, `App.kt`, `data/Repositories.kt` (the `doodles` export block only) | F1 |
| F3 | `DoodleStore` + `DoodleMetaCodec` + `DoodleMetaCodecTest` | `features/doodle/{DoodleStore,DoodleMetaCodec}.kt`, `DoodleMetaCodecTest` | F1 |
| F4 | `DoodleRenderer` + `DoodleView` (geometry, touch, square measure) | `features/doodle/{DoodleRenderer,DoodleView}.kt` | F1 |
| F5 | `DoodleActivity` (screen, toolbars, save pipeline, SAF + cropper hand-off, state, guard) + `strings_doodle.xml` | `features/doodle/DoodleActivity.kt`, `res/values/strings_doodle.xml`, manifest activity line | F2, F3, F4 |
| F6 | `domain/CanvasWidget.kt` + `WidgetRedaction.showsCanvasBitmap` + `WidgetRequestCodes.kt` + their tests | `domain/CanvasWidget.kt`, `domain/WidgetRedaction.kt` (add one function), `features/widget/WidgetRequestCodes.kt`, `CanvasWidgetTest`, `WidgetRequestCodesTest` | F1 (uses `Doodle.MAX_DIM_PX`) |
| F7 | `LiveCanvasWidgetProvider` + `res/xml/live_canvas_widget_info.xml` + two layouts + widget strings + manifest receiver | `features/widget/LiveCanvasWidgetProvider.kt`, `res/xml/live_canvas_widget_info.xml`, `res/layout/widget_live_canvas*.xml`, `res/values/strings.xml` (widget block), manifest | F6 |
| F8 | `WidgetRefresh.requestCanvas` + `requestAll` extension; call sites after save/delete | `features/system/WidgetRefresh.kt`, `DoodleActivity` call sites | F7 |
| F9 | Green-build note: F's own new tests must pass; the six **existing** contract classes stay H's single-writer scope (§6.3 phase 7), so F stops at "compiles + new tests green" and hands the pins to H | — (no test file) | F2, F5, F7, F8 |

### 6.2 Agent G — Couple Wrapped

| # | Task | Files (exclusive writer) | Depends on |
|---|---|---|---|
| G1 | `domain/CoupleWrapped.kt` (periods, sources, stats, aggregation) + `CoupleWrappedPeriodTest` + `CoupleWrappedTest` | `domain/CoupleWrapped.kt`, two test files | — |
| G2 | `CoupleWrappedCards` + `WrappedStrings` in the **same** `domain/CoupleWrapped.kt` + `WrappedCardsTest` | `domain/CoupleWrapped.kt` (second commit, same file), `WrappedCardsTest` | G1 |
| G3 | `WrappedSourcesLoader` (per-source `runCatching`) | `features/wrapped/WrappedSourcesLoader.kt` — **no** `data/Repositories.kt` edit, so G and F never share that file | G1 |
| G4 | `WrappedCardRenderer` + `WrappedPoster` (palette tokens only, locale-safe, money via `ExpenseSplit.formatMinor`) | `features/wrapped/{WrappedCardRenderer,WrappedPoster}.kt` | G2 |
| G5 | `ShareProvider` + manifest provider entry + `cacheDir/wrapped` lifecycle | `features/share/ShareProvider.kt`, manifest | — |
| G6 | `WrappedActivity` + `strings_wrapped.xml` + hub media tile + manifest activity | `features/wrapped/WrappedActivity.kt`, `res/values/strings_wrapped.xml`, `features/hub/RoadmapHubActivity.kt` (**media group only**, one tile), manifest | G3, G4, G5 |
| G7 | Green-build note: G's own new tests must pass; the existing contract classes are H's scope (phase 7) | — (no test file) | G5, G6 |

### 6.3 Ordering and write-scope collision rules

```text
phase 1 (parallel, no shared file):        F1  ──┐        G1 ──┐
phase 2 (parallel, no shared file):        F3 F4 F6 ──┤     G2 G3 G5 ──┤
phase 3 (shared files, serialised):        F2  (App.kt, MediaFiles.kt, Repositories.kt@export + its test)
                                            → F2 is the only agent that edits data/Repositories.kt and
                                              App.kt in this wave (G's bridge lives in features/wrapped,
                                              §4.5, precisely so these two files have one writer).
phase 4 (screens, parallel):               F5 ──┤            G6 ──┤
phase 5 (widget, after F6):                F7 F8 ──┘
phase 6 (hub, after F5/G6):                hub tiles — F does the Play tile, G the Media tile, in
                                           two separate edits (the file is one shared scope; the
                                           `addGroup`/tile-list region must not be edited concurrently)
phase 7 (contracts, single owner):         H  — manifest counts, hub shape, widget set, export/wipe,
                                           then the full gate.
```

Hard rules: one writer per file at a time; `data/Repositories.kt`, `App.kt`,
`features/hub/RoadmapHubActivity.kt`, `AndroidManifest.xml` and `res/values/strings.xml` are shared
scopes (each listed as a dependency above); a **new** test file belongs to the agent whose code it
pins; the six **existing** contract classes (`ManifestContractTest`, `RoadmapNavContractTest`,
`WidgetDeepLinkTest`, `WidgetRedactionTest`, `ExportDeleteContractTest`,
`WidgetKeyguardContractTest`) are H's sole write scope in phase 7, so no pin is edited by two agents;
every task declares its SPDX header and its `// docs/design/H_WIDGET_WRAPPED.md §x` reference in the
class KDoc, so H can map a failure to a section.

### 6.4 Acceptance for the wave

1. Every §5.4 pin is the exact new value (no `>=` ranges anywhere).
2. The §2.5 hard invariant is enforced by a pure rule, a source-order contract and a layout without
   an `ImageView` — and each of the three has a test.
3. No placeholder constants, no `TODO`, no dead code, and no debug log line that carries a file
   path, a hash or a stroke payload.
4. The export JSON carries `doodles[].path` and never bytes; `App.wipeAllData()` removes both the
   preferences and the directory.
5. The full gate in §5.6 is green, the emulator smoke passes, and `PROJECT_INDEX.md`/`CHANGELOG.md`
   are updated in the same change.

---

## 7. Risks and open points (stated, not hidden)

| Risk | Mitigation |
|---|---|
| `updatePeriodMillis="0"` weakens `WidgetDeepLinkTest`'s cadence pin | The new assertion is *stricter* in meaning (0 = never poll) and additionally requires the provider-driven refresh path; documented in §2.2 and the test's own KDoc. |
| A third widget provider and a first provider are real manifest surface | Both are `exported` exactly as narrowly as possible (receiver: the single platform action; provider: not exported, one read grant per share), and the pins are exact, not ranges. |
| `cacheDir/wrapped` growth | One poster per period, previous file of the same period deleted first, and the existing cache wipe covers delete-all. |
| Bundle size for the draft codec | `encodeDraft` caps strokes/points (`MAX_STROKES`, `MAX_POINTS_PER_STROKE`) and persists committed strokes only; a pathological document is truncated deterministically, documented in the engine KDoc. |
| `checkIns.all(10_000)` / `locations.history(5_000)` scanned for Wrapped | Both are existing capped reads, run once per screen open on `App.io`, filtered in memory; no new index and no schema change. If a real device ever exceeds the caps, the stat is a lower bound — documented rather than silently wrong. |
| Canvas sync is designed but not wired | §3.6 states exactly what Phase 3 must provide; `PROJECT_INDEX` §6 keeps remote content sync **open**, and §5.5 forbids describing `canvas.post` as shipped. |
| Request-code drift across the three widget providers | `WidgetRequestCodes` owns the arithmetic (tested); the two existing providers keep their private helpers and are never edited, so their shipped request codes cannot move. |

---

## 8. Reconciliation with the v1.1 tree (read first when implementing)

Two files of this wave already exist on the branch, written by parallel agents before this note was
final. They are **close to** this contract but not identical; the differences below are the complete
list, each with the one-line convergence. Unless the lead rules otherwise, the shape in §1–§4 is
normative and these two files are adjusted rather than replaced.

### 8.1 `domain/CoupleWrapped.kt` (exists, ~330 lines)

| Aspect | Tree today | This contract | Convergence |
|---|---|---|---|
| Entry points | `forMonth(year, month, input)` / `forYear(year, input)` returning `Summary` | `compute(period: WrappedPeriod, sources: WrappedSources): WrappedStats` plus the period helpers | Keep both: implement `compute` as the engine and make `forMonth`/`forYear` thin adapters (`compute(monthOf(...), sources)`), so the existing screen call sites and the new tests share one path |
| Period type | `enum Period { MONTH, YEAR }` + `year`/`month` fields on the summary | `WrappedPeriod(kind, start, endInclusive)` with `key`, `days`, `clampToToday` | Adopt `WrappedPeriod`; the summary keeps `year`/`month` as derived fields |
| Clan of cards | 5 fixed cards `DAYS, STREAK, PLACES, MEMORIES, MONEY` with copy inline | 5 layouts `COVER, STATS, PLACES, MOMENTS, MONEY`, copy from `WrappedStrings` | Keep the tree's five-panel story (it is better product-wise than COVER+4) but move the copy into `WrappedStrings`; the renderer then cannot hard-code English (§4.6) |
| Moods/activities | one `topMood` / `topActivity` string | `topMoods`/`topActivities` ≤ 3 with count-desc/label-asc ordering | Add the lists; `topKey` stays as the "first of the list" helper (same ordering, so no behaviour change for one item) |
| Missing stats | no capsules, photos only as a count, chores from a passed-in count | `capsulesOpened`, `albumPhotos`, chores from Monday week indices | Add the two fields and the chore-week mapping (§4.4) |
| Money | `formatMoney(minor, currency)` divides by 100 | `ExpenseSplit.formatMinor` (fraction digits from the ISO code) | Replace the body with `ExpenseSplit.formatMinor`: the tree version prints `1000.00 JPY` for ¥1,000, which is a real bug on a zero-decimal currency |
| Distance | `distanceMeters` passed in by the caller | engine computes it from the period's fixes (`maxDistanceMeters`) | Keep the field but fill it from the engine; a caller-supplied number cannot be unit-tested and duplicates `Geo` |
| Streak | consecutive days ending at `today` (or yesterday) | `longestCheckInStreak` + `finalCheckInStreak` **inside the period** | Keep `checkInStreak` as the "current streak" helper and add the two period-scoped numbers; the card uses the period one, the home surface keeps the current one |
| Locale | month names from a hard-coded `MONTHS` array | `DateTimeFormatter.ofPattern("LLLL yyyy", locale)` | Pass `periodLabel` in from the UI (`WrappedStrings`), so the engine stays free of locale decisions |

### 8.2 `domain/DoodlePayload.kt` (exists, ~150 lines)

| Aspect | Tree today | This contract | Convergence |
|---|---|---|---|
| Sync entity | `EVENT_ENTITY = "doodle.canvas"` | `CanvasTransfer.ENTITY = "canvas.post"` | Adopt the tree's `"doodle.canvas"` — it is already written and one constant is one constant; §3.3's schema and all caps are unchanged, only the literal changes |
| Framing cap | "relay and pairing tunnel cap a frame at 256 KiB after base64" | 16 KiB raw chunks (driven by the 32 KiB `SyncEntities` per-entity payload cap, §3.2) | No conflict: 16 KiB raw → 21.8 KiB base64 is *below* 256 KiB, so the tree's looser cap never binds. Keep 16 KiB and document that the 32 KiB entity cap is the binding one |
| Hash idempotency | SHA-256 of the image bytes is the identity | same (`CanvasTransfer.sha256Hex`, `DoodleStore.byHash`) | Aligned; `DoodlePayload` becomes the shared helper and `CanvasTransfer` delegates to it instead of duplicating `MessageDigest` |
| Lock surface | `widgetSummary` returns a constant + count string for the locked widget | §2.5: the locked surface renders **nothing but** the static placeholder (no count, no summary) | Keep `widgetSummary` for other neutral surfaces, but the live canvas widget must not call it: a drawing count is private activity. This is deliberately **stricter** than `C_UI_NAV` §3.4 (which permits counts like "2 unread") because a canvas count has no actionable meaning behind a lock |
| Caps | `MAX_IMAGE_PX = 1024`, `MAX_SYNC_BYTES = 512 KiB` | identical (§1.2, §3.3) | Aligned; `Doodle.MAX_DIM_PX`/`MAX_BYTES` and `DoodlePayload` should reference one owner (keeper: `Doodle`, with `DoodlePayload` delegating) |

### 8.3 Rule for the whole wave

When a tree file and this note disagree: **the smaller, already-tested change wins**, unless the
disagreement is one of the five hard invariants (§0.1) or the app-lock rule (§2.5). In that case this
note wins and the tree file changes, because those five are the ones a later reader cannot re-derive
from the code.
