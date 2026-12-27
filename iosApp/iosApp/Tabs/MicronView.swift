// SPDX-License-Identifier: AGPL-3.0-only
//
// SwiftUI renderer for parsed v0.1.48 micron + v0.1.50 form fields.
// Mirrors the Android `MicronView.kt` composable: heading levels,
// paragraphs, fields, tables, partials, literals, alignment, color/bg,
// link click handling (plain GET vs POST-with-fields), and inline-style
// runs. Bound to the same `Block` / `Inline` model that
// `commonMain/.../nomad/Micron.kt` produces, so feature parity is
// "render every node Android renders" — no parser duplication.
//
// Form-field interaction (per upstream Browser.py):
//   - `Inline.Field` runs render as native iOS inputs (TextField,
//     Toggle for checkbox, custom radio group).
//   - User input lands in a per-page `@State` dict keyed by field
//     name. Tapping an `Inline.Link` whose `fields` list is non-empty
//     fires `onLinkClickWithFields(target, submitDict)` — the caller
//     (NomadView) forwards as the request envelope's `data` field.
//   - Plain links (no `fields`) fire `onLinkClick(target, label)`.

import Shared
import SwiftUI

struct MicronView: View {
    let source: String
    /// Fires with the link target AND the link's own visible text —
    /// what the page author called the thing. The label rides along so a
    /// cross-node hop can name the destination it creates something
    /// better than a hash.
    var onLinkClick: (String, String) -> Void = { _, _ in }
    var onLinkClickWithFields: (String, [String: String]) -> Void = { _, _ in }
    /// Async fetcher for `\`{url}` partials. Default no-op — partials
    /// inside partials show "loading" forever (rare; matches upstream
    /// behavior of dropping refresh < 1s).
    ///
    /// ios-v1.0.105: takes the built request dict rather than the raw
    /// field list. A partial's field list obeys the same rules as a
    /// form-submit link's, `*` included (`Browser.py:766-811` is a copy
    /// of `:216-266`), so it is built here where the live widget values
    /// are, by the same shared helper Android uses.
    var fetchPartial: (String, [String: String]) async -> String? = { _, _ in nil }

    /// Parsed once per source change. The Kotlin parser runs on the
    /// caller thread; for typical pages it's microseconds.
    @State private var document: MicronDocument? = nil
    /// Live form-input values keyed by field name. Reset when [source]
    /// changes (a fresh fetch). Mirrors the Android
    /// `mutableStateMapOf<String, String>` lifecycle.
    @State private var fieldValues: [String: String] = [:]

    /// Bumped per partial id by a `p:<id>` link, re-keying that
    /// PartialBlockView's fetch task. Reset on every source swap.
    @State private var partialTicks: [String: Int] = [:]

    var body: some View {
        // ScrollViewReader nested inside the host's ScrollView (the one
        // in NomadView) is what lets a `#anchor` tap scroll that scroll
        // view to the block the anchor names.
        ScrollViewReader { proxy in
            VStack(alignment: .leading, spacing: 8) {
                if let doc = document {
                    let baseColor = parseHexColor(doc.pageFg, fallback: .primary)
                    let pageBg = parseHexColor(doc.pageBg, fallback: .clear)
                    // K/N exports List<Block> directly as [Block] in Swift,
                    // so the earlier `compactMap { $0 as? Block }` was a
                    // no-op the compiler flagged ("always succeeds").
                    let blocks = doc.blocks

                    ForEach(0..<blocks.count, id: \.self) { idx in
                        blockView(blocks[idx], baseColor: baseColor, proxy: proxy)
                            .id(idx)
                            // Section indent, per upstream
                            // MicronParser.py:418-422. Left only and
                            // capped — see the note on Android's
                            // MICRON_INDENT_STEP; the two platforms
                            // diverge from upstream identically.
                            .padding(.leading, micronIndent(blocks[idx]))
                    }
                    .padding(.horizontal, 4)
                    .background(pageBg)
                } else {
                    ProgressView()
                }
            }
        }
        .task(id: source) {
            // Re-parse + reset field state on every source swap.
            document = Micron.shared.parseDocument(source: source)
            fieldValues = seedFieldValues(from: document)
            partialTicks = [:]
        }
    }

    /// Link targets that never leave the device: `#anchor` jumps and
    /// `p:<id>` partial refreshes. Upstream checks both BEFORE any
    /// destination parsing and before a form POST goes out
    /// (`Browser.py:271-291`), so they stay page-local even on a link
    /// that carries form fields.
    ///
    /// Returns false when the target is real navigation for the caller —
    /// including an anchor this page does not declare, so the caller can
    /// say so instead of the tap looking dead.
    private func handledLocally(_ target: String, proxy: ScrollViewProxy) -> Bool {
        let parsed = LinkTargetKt.parseLinkTarget(raw: target)
        if let anchor = parsed as? LinkTarget.Anchor {
            guard let doc = document else { return false }
            let index: Int?
            if anchor.name.isEmpty {
                // Bare `#` means "next heading below the current
                // position" upstream. SwiftUI gives no scroll offset to
                // compare against, so we take the first heading — the
                // one divergence from Browser.py:337-348 here.
                index = doc.headingBlocks.first?.intValue
            } else {
                index = doc.anchors[anchor.name]?.intValue
            }
            guard let index = index else { return false }
            withAnimation { proxy.scrollTo(index, anchor: .top) }
            return true
        }
        if let refresh = parsed as? LinkTarget.PartialRefresh {
            for id in refresh.ids {
                partialTicks[id, default: 0] += 1
            }
            return true
        }
        return false
    }

    // MARK: - Block dispatch

    @ViewBuilder
    private func blockView(_ block: Block, baseColor: Color, proxy: ScrollViewProxy) -> some View {
        // Anchor / partial-refresh taps are intercepted here so they
        // never reach the caller's navigation handler.
        let dispatchLink: (String, String) -> Void = { target, label in
            if !handledLocally(target, proxy: proxy) { onLinkClick(target, label) }
        }
        let dispatchLinkWithFields: (String, [String: String]) -> Void = { target, data in
            if !handledLocally(target, proxy: proxy) { onLinkClickWithFields(target, data) }
        }
        if let h = block as? Block.Heading {
            HeadingBlockView(block: h, baseColor: baseColor, fieldValues: $fieldValues, onLinkClick: dispatchLink, onLinkClickWithFields: dispatchLinkWithFields)
        } else if let p = block as? Block.Paragraph {
            ParagraphBlockView(block: p, baseColor: baseColor, fieldValues: $fieldValues, onLinkClick: dispatchLink, onLinkClickWithFields: dispatchLinkWithFields)
        } else if let lit = block as? Block.Literal {
            LiteralBlockView(block: lit, baseColor: baseColor)
        } else if let tbl = block as? Block.Table {
            TableBlockView(
                block: tbl,
                baseColor: baseColor,
                fieldValues: $fieldValues,
                onLinkClick: dispatchLink,
                onLinkClickWithFields: dispatchLinkWithFields
            )
        } else if let part = block as? Block.Partial {
            PartialBlockView(
                block: part,
                baseColor: baseColor,
                fieldValues: $fieldValues,
                refreshTick: part.partialId.flatMap { partialTicks[$0] } ?? 0,
                fetchPartial: fetchPartial
            )
        } else if let hr = block as? Block.HorizontalRule {
            HorizontalRuleView(rune: Character(String(hr.rune)))
        } else {
            EmptyView()
        }
    }

    /// Pre-seed [fieldValues] from the parsed document so the initial
    /// render of TEXT inputs already shows their default text and any
    /// `prechecked` checkbox/radio is in fieldValues for submit.
    /// Mirrors the Android `LaunchedEffect(source)` block at
    /// MicronView.kt:91-115.
    private func seedFieldValues(from doc: MicronDocument?) -> [String: String] {
        guard let doc = doc else { return [:] }
        var out: [String: String] = [:]
        for blockObj in doc.blocks {
            let runs: [Inline]
            if let h = blockObj as? Block.Heading {
                runs = h.text
            } else if let p = blockObj as? Block.Paragraph {
                runs = p.runs
            } else {
                continue
            }
            for r in runs {
                guard let f = r as? Inline.Field else { continue }
                // Checkboxes accumulate (multi-select), so they must not
                // be skipped once the name is present; text inputs keep
                // first-seen and radios last-prechecked, matching urwid.
                if f.type != FieldType.checkbox && out[f.name] != nil { continue }
                switch f.type {
                case FieldType.text:
                    out[f.name] = f.value
                case FieldType.radio:
                    if f.prechecked { out[f.name] = f.value }
                case FieldType.checkbox:
                    if f.prechecked,
                       let next = LinkTargetKt.toggleCheckboxValue(
                        current: out[f.name], value: f.value, checked: true) {
                        out[f.name] = next
                    }
                default:
                    break
                }
            }
        }
        return out
    }
}

// MARK: - Heading

private struct HeadingBlockView: View {
    let block: Block.Heading
    let baseColor: Color
    @Binding var fieldValues: [String: String]
    let onLinkClick: (String, String) -> Void
    let onLinkClickWithFields: (String, [String: String]) -> Void

    var body: some View {
        let runs = block.text
        let size: CGFloat = block.level == 1 ? 22 : (block.level == 2 ? 18 : 15)
        VStack(alignment: alignment(block.align), spacing: 4) {
            Text(buildAttributedString(runs: runs, baseColor: baseColor, defaultBold: true))
                .font(.system(size: size, weight: .medium))
                .frame(maxWidth: .infinity, alignment: alignmentToFrame(block.align))
                .multilineTextAlignment(textAlign(block.align))
                .environment(\.openURL, makeMicronLinkAction(
                    fieldValues: fieldValues,
                    onLinkClick: onLinkClick,
                    onLinkClickWithFields: onLinkClickWithFields,
                ))
            FieldRowsView(runs: runs, fieldValues: $fieldValues)
        }
    }
}

// MARK: - Paragraph

private struct ParagraphBlockView: View {
    let block: Block.Paragraph
    let baseColor: Color
    @Binding var fieldValues: [String: String]
    let onLinkClick: (String, String) -> Void
    let onLinkClickWithFields: (String, [String: String]) -> Void

    var body: some View {
        let runs = block.runs
        // A paragraph that draws a box is preformatted whatever the
        // markup says — see the Android note and `looksPreformatted`.
        // Monospace, unwrapped, clipped at the viewport with its own
        // scroller, so the frame keeps its geometry and long lines end
        // at the screen edge instead of wrapping into a staircase (#58).
        let preformatted = PreformattedKt.looksPreformatted(lines: plainLines(runs))
        VStack(alignment: alignment(block.align), spacing: 4) {
            if preformatted {
                ScrollView(.horizontal, showsIndicators: false) {
                    Text(buildAttributedString(runs: runs, baseColor: baseColor, defaultBold: false))
                        .font(.system(size: 13, design: .monospaced))
                        .foregroundStyle(baseColor)
                        .fixedSize(horizontal: true, vertical: false)
                        .textSelection(.enabled)
                        .environment(\.openURL, makeMicronLinkAction(
                            fieldValues: fieldValues,
                            onLinkClick: onLinkClick,
                            onLinkClickWithFields: onLinkClickWithFields,
                        ))
                }
            } else {
                Text(buildAttributedString(runs: runs, baseColor: baseColor, defaultBold: false))
                    .font(.system(size: 14))
                    .foregroundStyle(baseColor)
                    .frame(maxWidth: .infinity, alignment: alignmentToFrame(block.align))
                    .multilineTextAlignment(textAlign(block.align))
                    .textSelection(.enabled)
                    .environment(\.openURL, makeMicronLinkAction(
                        fieldValues: fieldValues,
                        onLinkClick: onLinkClick,
                        onLinkClickWithFields: onLinkClickWithFields,
                    ))
            }
            FieldRowsView(runs: runs, fieldValues: $fieldValues)
        }
    }
}

/// The rendered text of `runs`, split back into source lines — what the
/// preformatted check looks at. Link labels count as text (they occupy
/// columns in a frame); fields do not.
private func plainLines(_ runs: [Inline]) -> [String] {
    let joined = runs.map { run -> String in
        if let t = run as? Inline.Text { return t.text }
        if let l = run as? Inline.Link { return l.label }
        return ""
    }.joined()
    return joined.components(separatedBy: "\n")
}

// MARK: - Literal pre-formatted block

private struct LiteralBlockView: View {
    let block: Block.Literal
    let baseColor: Color

    var body: some View {
        // Micron is written for an 80-column terminal, so a literal
        // block is routinely wider than a phone. It gets clipped at the
        // viewport and scrolls sideways on its own: the lines LOOK
        // shortened, the block keeps its shape, the type stays readable,
        // and nothing is lost.
        //
        // This replaces an ASCII-art autoshrink that scaled the font
        // down to fit, floored at 6pt. Past that floor the text wrapped
        // anyway — which is what destroys a box — and it only ran on
        // blocks a heuristic recognised as art, leaving every other
        // literal block to wrap untreated. One rule now covers them
        // all (#58), and it matches Android exactly.
        let joined = block.lines.joined(separator: "\n")
        ScrollView(.horizontal, showsIndicators: false) {
            Text(joined)
                .font(.system(size: 13, design: .monospaced))
                .foregroundStyle(baseColor)
                // No reflow: take the ideal (unwrapped) width and let
                // the scroller reach whatever falls off the edge.
                .fixedSize(horizontal: true, vertical: false)
                .textSelection(.enabled)
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
        }
        .background(Color.gray.opacity(0.18))
    }
}

/// One step of section indent — upstream's `SECTION_INDENT = 2`
/// terminal columns, as points at our body size.
private let micronIndentStep: CGFloat = 12
/// Indent stops deepening after this many steps.
private let micronMaxIndentSteps = 3

private func micronIndent(_ block: Block) -> CGFloat {
    CGFloat(min(Int(block.indent), micronMaxIndentSteps)) * micronIndentStep
}

// MARK: - Table

/// Renders a `Block.Table` as a real grid, matching Android.
///
/// Cells are micron, not text: upstream re-parses every line of the
/// formatted table (`MicronParser.py:210`), so formatting and links
/// inside a cell are live. Each cell therefore goes through the same
/// `buildAttributedString` path a paragraph does, links included.
/// Column widths come from the shared `tableColumnCharWidths`, so both
/// platforms make the same call about how wide a table wants to be — and
/// therefore the same call about whether it fits.
///
/// A table wider than the viewport gets the treatment #58 gave every
/// other over-wide block: it keeps its real geometry and scrolls
/// sideways, rather than sharing the width between eight columns until
/// each header wraps to one letter per line. `ViewThatFits` picks the
/// plain grid when it fits and the scrolling one when it does not.
///
/// Divergences from upstream, deliberate and shared with Android: cells
/// wrap rather than truncate, ``tN` is an upper bound rather than a
/// target, and a single column is capped (`MAX_TABLE_COLUMN_CHARS`) so
/// one long cell cannot drag the table several screens wide.
private struct TableBlockView: View {
    let block: Block.Table
    let baseColor: Color
    @Binding var fieldValues: [String: String]
    let onLinkClick: (String, String) -> Void
    let onLinkClickWithFields: (String, [String: String]) -> Void

    /// Rough advance width of one character at the 13pt table size, used
    /// for both the column widths and the ``tN` ceiling. Generous on
    /// purpose: cells are proportional and a bold header of capitals
    /// runs wider than the average character, and being short by a point
    /// costs a wrapped line where being long costs a little scroll.
    private let approxCharWidth: CGFloat = 8

    var body: some View {
        if !block.header.isEmpty {
            ViewThatFits(in: .horizontal) {
                grid
                ScrollView(.horizontal, showsIndicators: false) { grid }
            }
            .frame(maxWidth: maxTableWidth)
            .frame(maxWidth: .infinity, alignment: frameAlignment)
        }
    }

    /// The grid at its natural width: every column fixed at the width
    /// its widest cell asked for. Fixed rather than greedy is what lets
    /// `ViewThatFits` tell "fits" from "does not" — a column set to
    /// `maxWidth: .infinity` always claims to fit, however little space
    /// it is given.
    private var grid: some View {
        // Measured once here, not per row: each call crosses the Kotlin
        // bridge and every row wants the same answer.
        let widths = columnWidths
        return Grid(horizontalSpacing: 0, verticalSpacing: 0) {
            GridRow { cells(block.header, isHeader: true, widths: widths) }
            ForEach(0..<block.rows.count, id: \.self) { r in
                Divider()
                GridRow { cells(block.rows[r], isHeader: false, widths: widths) }
            }
        }
        .overlay(
            RoundedRectangle(cornerRadius: 6)
                .stroke(Color.secondary.opacity(0.35), lineWidth: 1)
        )
    }

    /// Per-column width in points: the shared character measurement at
    /// this font, plus the cell's own horizontal padding.
    private var columnWidths: [CGFloat] {
        let chars = MicronKt.tableColumnCharWidths(table: block)
        let padding: CGFloat = cellHorizontalPadding * 2
        return chars.map { n -> CGFloat in
            CGFloat(truncating: n) * approxCharWidth + padding
        }
    }

    private let cellHorizontalPadding: CGFloat = 8

    private var maxTableWidth: CGFloat {
        guard let budget = block.maxWidth else { return .infinity }
        return CGFloat(truncating: budget) * approxCharWidth
    }

    /// Where the box sits on the page when ``tN` has made it narrower
    /// than the available width. `block.align` is optional — no flag
    /// means the document's default, which is leading.
    private var frameAlignment: Alignment {
        guard let a = block.align else { return .leading }
        return alignmentToFrame(a)
    }

    @ViewBuilder
    private func cells(_ row: [[Inline]], isHeader: Bool, widths: [CGFloat]) -> some View {
        ForEach(0..<block.header.count, id: \.self) { col in
            gridCell(row: row, col: col, isHeader: isHeader, width: widths[col])
        }
    }

    /// One cell, split out of [cells] so the modifier chain and the
    /// `ForEach` are type-checked separately, with every parameter
    /// explicitly typed. Inline, the chain first presented as "unable to
    /// type-check this expression in reasonable time" — which was the
    /// compiler labouring over a call that matches no overload at all,
    /// visible as a plain error once the expression was small enough.
    ///
    /// That call was `.frame(width:maxHeight:)`: `width` belongs to the
    /// fixed-size overload and `maxHeight` to the flexible one, and
    /// there is no overload carrying both. A fixed width in the flexible
    /// form is minWidth == maxWidth, which is what this uses.
    @ViewBuilder
    private func gridCell(row: [[Inline]], col: Int, isHeader: Bool, width: CGFloat) -> some View {
        let background: Color = isHeader ? Color.secondary.opacity(0.15) : Color.clear
        cellView(col < row.count ? row[col] : [], col: col, isHeader: isHeader)
            .frame(minWidth: width, maxWidth: width, maxHeight: .infinity)
            .background(background)
            .overlay(alignment: .leading) {
                if col > 0 {
                    Rectangle()
                        .fill(Color.secondary.opacity(0.35))
                        .frame(width: 1)
                }
            }
    }

    @ViewBuilder
    private func cellView(_ cell: [Inline], col: Int, isHeader: Bool) -> some View {
        let align = col < block.columnAligns.count ? block.columnAligns[col] : Align.left
        Text(buildAttributedString(runs: cell, baseColor: baseColor, defaultBold: isHeader))
            .font(.system(size: 13))
            .foregroundStyle(baseColor)
            .multilineTextAlignment(textAlign(align))
            .frame(maxWidth: .infinity, alignment: alignmentToFrame(align))
            .padding(.horizontal, cellHorizontalPadding)
            .padding(.vertical, 6)
            .textSelection(.enabled)
            .environment(\.openURL, makeMicronLinkAction(
                fieldValues: fieldValues,
                onLinkClick: onLinkClick,
                onLinkClickWithFields: onLinkClickWithFields,
            ))
    }
}

// MARK: - Partial server-side include

/// Fetches the partial URL when it appears, then renders the response
/// body as another MicronView. Refresh timer if `refreshSeconds` set;
/// recursive partial uses default no-op fetcher to prevent loops.
private struct PartialBlockView: View {
    let block: Block.Partial
    let baseColor: Color
    @Binding var fieldValues: [String: String]
    /// Bumped by a `p:<id>` link naming this partial's `pid`. Part of
    /// the task id, so a bump re-runs the fetch.
    let refreshTick: Int
    let fetchPartial: (String, [String: String]) async -> String?

    @State private var content: String? = nil
    @State private var failed: String? = nil

    var body: some View {
        Group {
            if let sub = content {
                MicronView(source: sub)
            } else if let err = failed {
                Text("⚠ partial failed: \(err) (\(block.url))")
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundStyle(.red)
            } else {
                Text("⧖ Loading \(block.url)…")
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundStyle(baseColor.opacity(0.6))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 6)
                    .background(Color.gray.opacity(0.18))
            }
        }
        .task(id: "\(block.url)|\(block.refreshSeconds?.description ?? "")|\(refreshTick)") {
            // Tight fetch loop with optional refresh; refresh < 1s
            // dropped at parse time per upstream MicronParser.py.
            while !Task.isCancelled {
                // Built at fetch time so a refreshing partial sees the
                // widget values as they are now (Browser.py:766-811).
                let data = LinkTargetKt.buildFormSubmitData(
                    linkFields: block.fields, fieldValues: fieldValues)
                let res = await fetchPartial(block.url, data)
                content = res
                failed = res == nil ? "no content" : nil
                guard let refresh = block.refreshSeconds else { break }
                try? await Task.sleep(nanoseconds: UInt64(refresh.doubleValue * 1_000_000_000))
            }
        }
    }
}

// MARK: - Horizontal rule

private struct HorizontalRuleView: View {
    let rune: Character

    var body: some View {
        if rune == "─" {
            Divider()
        } else {
            Text(String(repeating: String(rune), count: 48))
                .font(.system(size: 12, design: .monospaced))
                .foregroundStyle(Color.gray.opacity(0.5))
                // A fixed 48 runes overflows a narrow phone and used to
                // wrap onto a second row, reading as two dividers.
                .lineLimit(1)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

// MARK: - Field rows under a block

/// Renders every `Inline.Field` inside [runs] beneath the paragraph's
/// text. TEXT → TextField (SecureField if masked), CHECKBOX → Toggle,
/// RADIO → custom Button row (since SwiftUI's Picker doesn't fit the
/// per-option-line micron model). Field state lives in the parent's
/// [fieldValues] binding so a Send link below collects current values.
private struct FieldRowsView: View {
    let runs: [Inline]
    @Binding var fieldValues: [String: String]

    var body: some View {
        let fields = runs.compactMap { $0 as? Inline.Field }
        if !fields.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                ForEach(0..<fields.count, id: \.self) { i in
                    fieldRow(fields[i])
                }
            }
        }
    }

    @ViewBuilder
    private func fieldRow(_ field: Inline.Field) -> some View {
        switch field.type {
        case FieldType.text:
            TextInputField(field: field, fieldValues: $fieldValues)
        case FieldType.checkbox:
            CheckboxField(field: field, fieldValues: $fieldValues)
        case FieldType.radio:
            RadioField(field: field, fieldValues: $fieldValues)
        default:
            EmptyView()
        }
    }
}

private struct TextInputField: View {
    let field: Inline.Field
    @Binding var fieldValues: [String: String]

    var body: some View {
        // Security S7 (v0.1.60): cap pasted input by byte size so a
        // hostile peer can't make us ship multi-MB form values.
        let maxBytes: Int = max(64, min(4096, Int(field.width) * 4))

        VStack(alignment: .leading, spacing: 2) {
            Text(field.name)
                .font(.caption)
                .foregroundStyle(.secondary)
            Group {
                if field.masked {
                    SecureField("", text: binding(maxBytes: maxBytes))
                } else {
                    TextField("", text: binding(maxBytes: maxBytes))
                }
            }
            .textFieldStyle(.roundedBorder)
            .autocorrectionDisabled(true)
            .textInputAutocapitalization(.never)
        }
    }

    private func binding(maxBytes: Int) -> Binding<String> {
        Binding(
            get: { fieldValues[field.name] ?? field.value },
            set: { incoming in
                if incoming.utf8.count <= maxBytes {
                    fieldValues[field.name] = incoming
                }
            }
        )
    }
}

private struct CheckboxField: View {
    let field: Inline.Field
    @Binding var fieldValues: [String: String]

    var body: some View {
        Toggle(isOn: binding) {
            Text(field.label.isEmpty ? field.name : field.label)
        }
    }

    /// v0.1.61 / Browser.py:226-241 — an unchecked checkbox is OMITTED
    /// from the submit dict, not sent as "". Removing the key when the
    /// user unchecks keeps the upstream-server `if "field_x" in env`
    /// test working.
    ///
    /// ios-v1.0.105 / Browser.py:255-266 — several boxes may share one
    /// field name (micron's multi-select), so the map entry holds the
    /// comma-joined list of selected values and this box is checked iff
    /// its own value is in that list. Shared with Android through the
    /// Kotlin helpers so both platforms build the same wire value.
    private var binding: Binding<Bool> {
        Binding(
            get: { LinkTargetKt.isCheckboxChecked(current: fieldValues[field.name], value: field.value) },
            set: { now in
                let next = LinkTargetKt.toggleCheckboxValue(
                    current: fieldValues[field.name], value: field.value, checked: now)
                if let next = next { fieldValues[field.name] = next }
                else { fieldValues.removeValue(forKey: field.name) }
            }
        )
    }
}

private struct RadioField: View {
    let field: Inline.Field
    @Binding var fieldValues: [String: String]

    var body: some View {
        let selected = (fieldValues[field.name] ?? "") == field.value
        Button {
            fieldValues[field.name] = field.value
        } label: {
            HStack(spacing: 8) {
                Image(systemName: selected ? "largecircle.fill.circle" : "circle")
                    .foregroundStyle(selected ? Color.accentColor : .secondary)
                Text(field.label.isEmpty ? field.value : field.label)
                    .foregroundStyle(.primary)
                Spacer()
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Helpers

/// Custom URL scheme used to carry micron link taps from
/// `AttributedString.link` into our `OpenURLAction` handler.
/// `nomad-get://n?t=<target>` for plain navigation links;
/// `nomad-post://n?t=<target>&f=<field>&f=<field>...` for form-
/// submit links. The handler decodes `t` + `f` query items and
/// dispatches to onLinkClick / onLinkClickWithFields with the live
/// fieldValues dict — so values reflect what the user typed at tap
/// time, not at render time.
private let micronLinkSchemeGet  = "nomad-get"
private let micronLinkSchemePost = "nomad-post"

/// Build an inline AttributedString from a list of `Inline` runs,
/// honoring `Inline.Text.style` (bold/italic/underline/fg/bg) and
/// wrapping `Inline.Link` runs in a `link` attribute so Compose-equivalent
/// inline tap dispatch works (SwiftUI's `Text(AttributedString)` makes
/// link spans tappable and routes through `\.openURL`).
/// `Inline.Field` runs render as nothing inline (the actual input
/// widget appears below the paragraph in [FieldRowsView]).
///
/// Pre-fix MicronView rendered links twice: once inline as styled-but-
/// inert text and again as a separate tappable row beneath the
/// paragraph. Users tapped the underlined inline text, nothing
/// happened, and the actual control was a few lines down. Surfacing
/// link taps inline matches what every browser does and removes the
/// double-render entirely.
private func buildAttributedString(runs: [Inline], baseColor: Color, defaultBold: Bool) -> AttributedString {
    var combined = AttributedString()
    for run in runs {
        if let t = run as? Inline.Text {
            var part = AttributedString(t.text)
            applyStyle(&part, style: t.style, baseColor: baseColor, defaultBold: defaultBold)
            combined.append(part)
        } else if let l = run as? Inline.Link {
            var part = AttributedString(l.label)
            // Link styling: accent + underline + (inherited) bold for
            // headings. inlinePresentationIntent.stronglyEmphasized
            // respects the surrounding Text's `.font(.system(size:))`
            // size — setting `part.font = .system(size: N).bold()`
            // would shrink links in h1/h2 down to a fixed size.
            part.foregroundColor = Color.accentColor
            part.underlineStyle = .single
            if defaultBold { part.inlinePresentationIntent = .stronglyEmphasized }
            part.link = micronLinkURL(target: l.target, label: l.label, fields: l.fields)
            combined.append(part)
        }
        // Inline.Field intentionally not appended.
    }
    return combined
}

/// Build the custom-scheme URL we plant in an `AttributedString.link`
/// attribute. URLComponents handles percent-escaping so targets with
/// `:`, `/`, `=`, `&`, or `?` survive a round-trip through the
/// SwiftUI link-tap pipeline.
private func micronLinkURL(target: String, label: String, fields: [String]) -> URL? {
    var comps = URLComponents()
    comps.scheme = fields.isEmpty ? micronLinkSchemeGet : micronLinkSchemePost
    comps.host = "n"
    var items: [URLQueryItem] = [
        URLQueryItem(name: "t", value: target),
        // The label has to survive the round trip through the custom
        // URL, since that is the only channel between the renderer and
        // the tap handler.
        URLQueryItem(name: "l", value: label),
    ]
    for f in fields {
        items.append(URLQueryItem(name: "f", value: f))
    }
    comps.queryItems = items
    return comps.url
}

/// Build an OpenURLAction that decodes our micron-link custom URLs
/// and dispatches to the right callback with the live fieldValues
/// dict. Returns `.systemAction` for anything that isn't one of our
/// schemes so the caller (or the system) can still handle other URLs.
private func makeMicronLinkAction(
    fieldValues: [String: String],
    onLinkClick: @escaping (String, String) -> Void,
    onLinkClickWithFields: @escaping (String, [String: String]) -> Void,
) -> OpenURLAction {
    OpenURLAction { url in
        guard url.scheme == micronLinkSchemeGet || url.scheme == micronLinkSchemePost,
              let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let target = comps.queryItems?.first(where: { $0.name == "t" })?.value
        else {
            return .systemAction
        }
        if url.scheme == micronLinkSchemePost {
            let fields = comps.queryItems?
                .filter { $0.name == "f" }
                .compactMap { $0.value } ?? []
            onLinkClickWithFields(target, buildSubmitData(fields: fields, fieldValues: fieldValues))
        } else {
            let label = comps.queryItems?.first(where: { $0.name == "l" })?.value ?? ""
            onLinkClick(target, label)
        }
        return .handled
    }
}

/// Build the form-submit dict for a POST link tap.
///
/// Delegates to the shared Kotlin `buildFormSubmitData` (SPEC §11.6.2)
/// so iOS and Android submit byte-identical dicts. Rules, all upstream
/// `Browser.py:216-266`:
///   `*`         → all fields on the page, not just the named ones
///   `key=value` → `var_<key>` (URL-query param)
///   `<name>`    → `field_<name>`; OMITTED when the widget is absent
///                 (unchecked checkbox / untouched radio), because
///                 servers test `if "field_x" in env`.
private func buildSubmitData(fields: [String], fieldValues: [String: String]) -> [String: String] {
    LinkTargetKt.buildFormSubmitData(linkFields: fields, fieldValues: fieldValues)
}

private func applyStyle(_ part: inout AttributedString, style: InlineStyle, baseColor: Color, defaultBold: Bool) {
    part.foregroundColor = parseHexColor(style.fg, fallback: baseColor)
    // Use InlinePresentationIntent — these are "logical" weight/style
    // markers that the renderer composes with the surrounding Text's
    // `.font(.system(size:))`, so headings stay h-sized when a span
    // is bold/italic. Setting `part.font = ...` with an explicit size
    // would clobber the heading's size for that span.
    var intent: InlinePresentationIntent = []
    if style.bold || defaultBold { intent.insert(.stronglyEmphasized) }
    if style.italic              { intent.insert(.emphasized) }
    if !intent.isEmpty           { part.inlinePresentationIntent = intent }
    if style.underline           { part.underlineStyle = .single }
}

private func alignment(_ a: Align) -> HorizontalAlignment {
    switch a {
    case Align.left:   return .leading
    case Align.center: return .center
    case Align.right:  return .trailing
    default:           return .leading
    }
}

private func alignmentToFrame(_ a: Align) -> Alignment {
    switch a {
    case Align.left:   return .leading
    case Align.center: return .center
    case Align.right:  return .trailing
    default:           return .leading
    }
}

private func textAlign(_ a: Align) -> TextAlignment {
    switch a {
    case Align.left:   return .leading
    case Align.center: return .center
    case Align.right:  return .trailing
    default:           return .leading
    }
}

/// Parse a 3- or 6-digit hex color (no leading #). Returns [fallback]
/// on any malformed input. Mirrors the Android `parseHexColor` so a
/// page rendered on Android and iOS shows the same accent / heading
/// tints.
private func parseHexColor(_ code: String?, fallback: Color) -> Color {
    guard let code = code, !code.isEmpty else { return fallback }
    let r: Int
    let g: Int
    let b: Int
    let chars = Array(code)
    if chars.count == 3 {
        guard let rh = Int(String(chars[0]), radix: 16),
              let gh = Int(String(chars[1]), radix: 16),
              let bh = Int(String(chars[2]), radix: 16) else { return fallback }
        r = rh * 0x11; g = gh * 0x11; b = bh * 0x11
    } else if chars.count == 6 {
        guard let rh = Int(String(chars[0..<2]), radix: 16),
              let gh = Int(String(chars[2..<4]), radix: 16),
              let bh = Int(String(chars[4..<6]), radix: 16) else { return fallback }
        r = rh; g = gh; b = bh
    } else {
        return fallback
    }
    return Color(red: Double(r) / 255.0, green: Double(g) / 255.0, blue: Double(b) / 255.0)
}
