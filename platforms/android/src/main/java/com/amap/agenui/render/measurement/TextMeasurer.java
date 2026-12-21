package com.amap.agenui.render.measurement;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Html;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;

import com.amap.agenui.AGenUI;
import com.amap.agenui.EdgeInsetsValue;
import com.amap.agenui.render.style.StyleHelper;
import com.amap.agenui.render.style.TextDirectionSupport;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Synchronous text / rich-text measurement backed by thread-safe text primitives.
 *
 * Yoga reaches this measurer for Text / RichText leaf nodes when at least one axis still depends
 * on content after style resolution. Typical trigger cases:
 * 1. `width:auto` + `height:auto`: both sides come from the text's intrinsic layout.
 * 2. Parent passes AT_MOST / EXACT width and text wrapping determines the final height.
 * 3. Height is constrained by EXACT / AT_MOST and the text layout must be clamped accordingly.
 * 4. Both axes become EXACT from the parent; Yoga may still callback, and this measurer must
 *    honor the incoming constraints instead of recomputing arbitrary free size.
 *
 * If both width and height are already fully resolved by Yoga without consulting content, the
 * callback can be skipped even though a text measurer is registered.
 *
 * The synchronous measurement path runs on the engine's worker thread, so it must stay out of the
 * Android View measure/layout contract. This implementation mirrors the metric-affecting subset of
 * `StyleHelper.applyTextStyles()` onto `TextPaint + StaticLayout`, keeping measure and render
 * close enough while avoiding off-screen `TextView` work on a non-UI thread.
 */
public final class TextMeasurer {

    // RichText render uses 16sp (RichTextComponent.setTextSize(SP,16)); keep its measure
    // default on the same sp convention. Text's default is computed at the entry points via
    // standardUnitToPx(FONT_SIZE_A2UI) so measure matches render (dp) exactly.
    private static final float DEFAULT_RICH_TEXT_SIZE_SP = 16f;
    private static final ThreadLocal<TextPaint> THREAD_LOCAL_PAINT = new ThreadLocal<TextPaint>() {
        @Override
        protected TextPaint initialValue() {
            return new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        }
    };

    /**
     * Metric-affecting text style snapshot shared by the layout builder.
     */
    private static final class TextLayoutStyle {
        final TextPaint paint;
        final float lineSpacingAddPx;
        final float lineSpacingMultiplier;
        final int maxLines;
        final TextUtils.TruncateAt ellipsize;
        /**
         * Target line-box height in px, &gt;0 when a CSS {@code line-height} is declared.
         * Rendered via a {@link StyleHelper.CenteredLineHeightSpan} applied to the text so
         * that the glyphs sit vertically centered inside the line box (matches Harmony/iOS).
         * When 0, no line-height adjustment is performed and the TextView's natural metrics
         * are used.
         */
        final int lineHeightPx;

        TextLayoutStyle(TextPaint paint,
                        float lineSpacingAddPx,
                        float lineSpacingMultiplier,
                        int maxLines,
                        TextUtils.TruncateAt ellipsize,
                        int lineHeightPx) {
            this.paint = paint;
            this.lineSpacingAddPx = lineSpacingAddPx;
            this.lineSpacingMultiplier = lineSpacingMultiplier;
            this.maxLines = maxLines;
            this.ellipsize = ellipsize;
            this.lineHeightPx = lineHeightPx;
        }
    }

    private TextMeasurer() {
    }

    public static MeasureResult measureText(Context context,
                                            String paramJson,
                                            float maxWidth,
                                            int widthMode,
                                            float maxHeight,
                                            int heightMode,
                                            String direction) {
        return measureInternal(
                context,
                paramJson,
                false,
                StyleHelper.standardUnitToPx(context, StyleHelper.StyleDefaults.FONT_SIZE_A2UI),
                maxWidth,
                widthMode,
                maxHeight,
                heightMode,
                TextDirectionSupport.resolveDirection(direction));
    }

    public static MeasureResult measureRichText(Context context,
                                                String paramJson,
                                                float maxWidth,
                                                int widthMode,
                                                float maxHeight,
                                                int heightMode,
                                                String direction) {
        return measureInternal(
                context,
                paramJson,
                true,
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                        DEFAULT_RICH_TEXT_SIZE_SP, context.getResources().getDisplayMetrics()),
                maxWidth,
                widthMode,
                maxHeight,
                heightMode,
                TextDirectionSupport.resolveDirection(direction));
    }

    private static MeasureResult measureInternal(Context context,
                                                 String paramJson,
                                                 boolean richText,
                                                 float defaultTextSizePx,
                                                 float maxWidth,
                                                 int widthMode,
                                                 float maxHeight,
                                                 int heightMode,
                                                 int pageDirection) {
        try {
            JSONObject root = new JSONObject(paramJson);
            JSONObject styles = root.optJSONObject("styles");
            CharSequence text = richText
                    ? extractRichText(root)
                    : extractPlainText(root);
            float effectiveMaxWidth = resolveEffectiveMaxWidth(
                    context, styles, maxWidth, widthMode, pageDirection);
            return measureTextValue(
                    context,
                    text,
                    styles,
                    effectiveMaxWidth,
                    widthMode,
                    maxHeight,
                    heightMode,
                    defaultTextSizePx,
                    pageDirection);
        } catch (Exception ignored) {
            return MeasureResult.zero();
        }
    }

    static MeasureResult measureTextValue(Context context,
                                          CharSequence text,
                                          JSONObject styles,
                                          float maxWidth,
                                          int widthMode,
                                          float maxHeight,
                                          int heightMode,
                                          int pageDirection) {
        return measureTextValue(
                context,
                text,
                styles,
                maxWidth,
                widthMode,
                maxHeight,
                heightMode,
                StyleHelper.standardUnitToPx(context, StyleHelper.StyleDefaults.FONT_SIZE_A2UI),
                pageDirection);
    }

    private static MeasureResult measureTextValue(Context context,
                                                  CharSequence text,
                                                  JSONObject styles,
                                                  float maxWidth,
                                                  int widthMode,
                                                  float maxHeight,
                                                  int heightMode,
                                                  float defaultTextSizePx,
                                                  int pageDirection) {
        // Shared text primitive used by Text/RichText and by hybrid measurers that need to
        // measure inner labels with the same metric-affecting style subset as Android rendering.
        if (context == null || TextUtils.isEmpty(text)) {
            return MeasureResult.zero();
        }

        try {
            TextLayoutStyle layoutStyle = buildTextLayoutStyle(context, styles, defaultTextSizePx);
            int constrainedWidthPx = resolveConstraintPx(context, maxWidth);
            int constrainedHeightPx = resolveConstraintPx(context, maxHeight);
            CharSequence displayText = maybeEllipsizeForLegacySingleLine(
                    text,
                    layoutStyle,
                    constrainedWidthPx,
                    widthMode);
            int layoutWidthPx = resolveLayoutWidthPx(
                    displayText,
                    layoutStyle.paint,
                    constrainedWidthPx,
                    widthMode);

            int desiredWidthPx = 0;
            int desiredHeightPx = 0;
            int lineCount = 0;
            if (layoutWidthPx > 0) {
                CharSequence layoutText = applyCenteredLineHeightIfNeeded(displayText, layoutStyle);
                Layout layout = buildLayout(layoutText, layoutStyle, layoutWidthPx);
                lineCount = resolveVisibleLineCount(layout, layoutStyle.maxLines);
                desiredWidthPx = resolveDesiredWidthPx(layout, lineCount);
                desiredHeightPx = resolveDesiredHeightPx(layout, lineCount);
            }

            int measuredWidthPx = resolveMeasuredSizePx(desiredWidthPx, constrainedWidthPx, widthMode);
            int measuredHeightPx = resolveMeasuredSizePx(desiredHeightPx, constrainedHeightPx, heightMode);

            // On certain devices (e.g. Mi 11, density=2.625), when a Text component has padding,
            // a single character may be shown with an ellipsis even though the text could actually fit. This is because properties like padding
            // lose precision during pixel conversion: Yoga computes precisely in A2UI's floating-point space,
            // borderBox = contentWidth + paddingLeft + paddingRight, but each value is converted independently to
            // integer pixels, so the content area shrinks: round(borderBoxPx) - round(padPx) - round(padPx) < contentPx.
            // The +1 corrects this precision loss and ensures the content area is not under-allocated.
            int ceilW = (int) Math.ceil(StyleHelper.pxToA2ui(context, measuredWidthPx)) + 1;
            int ceilH = (int) Math.ceil(StyleHelper.pxToA2ui(context, measuredHeightPx)) + 1;

            return MeasureResult.sync(
                    ceilW,
                    ceilH,
                    lineCount);
        } catch (Exception ignored) {
            return MeasureResult.zero();
        }
    }

    private static CharSequence extractPlainText(JSONObject root) {
        return extractTextValue(root.opt("text"), root.opt("label"));
    }

    private static CharSequence extractRichText(JSONObject root) {
        CharSequence raw = extractTextValue(root.opt("text"), root.opt("label"));
        if (TextUtils.isEmpty(raw)) {
            return "";
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Spanned spanned = Html.fromHtml(raw.toString(), Html.FROM_HTML_MODE_LEGACY);
            return spanned == null ? "" : spanned;
        }
        return Html.fromHtml(raw.toString());
    }

    private static CharSequence extractTextValue(Object primary, Object fallback) {
        CharSequence value = resolveText(primary);
        if (!TextUtils.isEmpty(value)) {
            return value;
        }
        return resolveText(fallback);
    }

    private static CharSequence resolveText(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return "";
        }
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            String literal = object.optString("literalString", "");
            if (!TextUtils.isEmpty(literal)) {
                return literal;
            }
            return object.optString("path", "");
        }
        return String.valueOf(value);
    }

    /**
     * Resolves the metric-affecting text styles by delegating to the single source of truth
     * `StyleHelper.ParsedTextStyles` (shared with `StyleHelper.applyTextStyles()`): typeface,
     * text size, line height, max lines and ellipsis. Only the application target differs
     * (TextPaint + StaticLayout here vs TextView in render).
     */
    private static TextLayoutStyle buildTextLayoutStyle(Context context,
                                                        JSONObject styles,
                                                        float defaultTextSizePx) {
        TextPaint paint = obtainThreadLocalPaint(context, defaultTextSizePx);
        StyleHelper.ParsedTextStyles p = StyleHelper.ParsedTextStyles.from(toMap(styles), context);

        paint.setTypeface(StyleHelper.createWeightedTypeface(p.fontFamily, p.fontWeight, p.fontWeightIsNumeric));
        // Explicit font-size -> a2ui->px (identical to render); absent -> caller default px
        // (Text: standardUnitToPx(FONT_SIZE_A2UI) == render dp; RichText: 16sp).
        float textSizePx = p.hasFontSize
                ? StyleHelper.standardUnitToPx(context, p.fontSizeA2ui)
                : defaultTextSizePx;
        paint.setTextSize(textSizePx);

        int lineHeightPx = p.resolveLineHeightPx(paint.getTextSize());
        int maxLines = p.lineClamp > 0 ? p.lineClamp : Integer.MAX_VALUE;
        TextUtils.TruncateAt ellipsize = StyleHelper.ParsedTextStyles.resolveEllipsize(p.textOverflow, maxLines);

        return new TextLayoutStyle(
                paint,
                0f,
                1f,
                maxLines,
                ellipsize,
                lineHeightPx);
    }

    /** Converts a JSONObject style bag into a Map so it can reuse StyleHelper.ParsedTextStyles.from(). */
    private static Map<String, Object> toMap(JSONObject json) {
        if (json == null) return null;
        Map<String, Object> map = new HashMap<>(json.length());
        for (Iterator<String> it = json.keys(); it.hasNext(); ) {
            String key = it.next();
            Object value = json.opt(key);
            map.put(key, value == JSONObject.NULL ? null : value);
        }
        return map;
    }

    private static TextPaint obtainThreadLocalPaint(Context context, float defaultTextSizePx) {
        TextPaint paint = THREAD_LOCAL_PAINT.get();
        paint.reset();
        paint.setFlags(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        // DO NOT set linearText=true here. LinearText uses sub-pixel glyph metrics
        // which are slightly narrower than the pixel-snapped metrics used by the
        // rendering TextView. This systematic bias (~2-3px for CJK+digits strings)
        // causes Yoga's cache rule YGMeasureModeNewMeasureSizeIsStricterAndStillValid
        // to consider a fit-content width valid (lastComputedWidth <= newSize) when
        // the rendered text actually wraps at that width — resulting in a 1-line box
        // for 2-line content. Removing linearText aligns measurement with rendering.
        paint.density = context.getResources().getDisplayMetrics().density;
        paint.setTypeface(Typeface.DEFAULT);
        // defaultTextSizePx is already in px (Text: dp == render; RichText: 16sp); apply directly.
        paint.setTextSize(defaultTextSizePx);
        return paint;
    }

    private static CharSequence maybeEllipsizeForLegacySingleLine(CharSequence text,
                                                                  TextLayoutStyle style,
                                                                  int constrainedWidthPx,
                                                                  int widthMode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                || widthMode == MeasurementSupport.MODE_UNDEFINED
                || constrainedWidthPx <= 0
                || style.maxLines != 1
                || style.ellipsize == null) {
            return text;
        }
        return TextUtils.ellipsize(text, style.paint, constrainedWidthPx, style.ellipsize);
    }

    /**
     * When the text style carries a {@code line-height} value, wrap the text in a
     * {@link SpannableString} and apply a {@link StyleHelper.CenteredLineHeightSpan}. The
     * measured layout then reports a height that matches what {@code StyleHelper.applyTextStyles}
     * applies at render time, keeping Yoga's measurement and the final TextView drawing in sync.
     */
    private static CharSequence applyCenteredLineHeightIfNeeded(CharSequence text, TextLayoutStyle style) {
        if (style.lineHeightPx <= 0 || text == null || text.length() == 0) {
            return text;
        }
        SpannableString ss = (text instanceof SpannableString)
                ? (SpannableString) text
                : new SpannableString(text);
        StyleHelper.CenteredLineHeightSpan[] existing =
                ss.getSpans(0, ss.length(), StyleHelper.CenteredLineHeightSpan.class);
        for (StyleHelper.CenteredLineHeightSpan span : existing) {
            ss.removeSpan(span);
        }
        ss.setSpan(new StyleHelper.CenteredLineHeightSpan(style.lineHeightPx),
                0, ss.length(),
                Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        return ss;
    }

    @SuppressLint("WrongConstant")
    private static Layout buildLayout(CharSequence text, TextLayoutStyle style, int layoutWidthPx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            StaticLayout.Builder builder = StaticLayout.Builder.obtain(
                    text,
                    0,
                    text.length(),
                    style.paint,
                    layoutWidthPx);
            builder.setAlignment(Layout.Alignment.ALIGN_NORMAL);
            builder.setIncludePad(true);
            builder.setLineSpacing(style.lineSpacingAddPx, style.lineSpacingMultiplier);
            builder.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
            builder.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
            if (style.maxLines < Integer.MAX_VALUE) {
                builder.setMaxLines(style.maxLines);
            }
            if (style.ellipsize != null) {
                builder.setEllipsize(style.ellipsize);
            }
            return builder.build();
        }

        return new StaticLayout(
                text,
                style.paint,
                layoutWidthPx,
                Layout.Alignment.ALIGN_NORMAL,
                style.lineSpacingMultiplier,
                style.lineSpacingAddPx,
                true);
    }

    private static int resolveLayoutWidthPx(CharSequence text,
                                            TextPaint paint,
                                            int constrainedWidthPx,
                                            int widthMode) {
        if (widthMode == MeasurementSupport.MODE_EXACTLY
                || widthMode == MeasurementSupport.MODE_AT_MOST) {
            return Math.max(constrainedWidthPx, 0);
        }

        float desiredWidth = Layout.getDesiredWidth(text, paint);
        if (Float.isNaN(desiredWidth) || Float.isInfinite(desiredWidth)) {
            return 0;
        }
        return Math.max((int) Math.ceil(desiredWidth), 1);
    }

    private static int resolveDesiredWidthPx(Layout layout, int lineCount) {
        int desiredWidthPx = 0;
        for (int i = 0; i < lineCount; i++) {
            desiredWidthPx = Math.max(
                    desiredWidthPx,
                    (int) Math.ceil(layout.getLineRight(i) - layout.getLineLeft(i)));
            if (layout.getEllipsisCount(i) > 0) {
                desiredWidthPx = Math.max(desiredWidthPx, layout.getWidth());
            }
        }
        return desiredWidthPx;
    }

    private static int resolveDesiredHeightPx(Layout layout, int lineCount) {
        if (lineCount <= 0) {
            return 0;
        }
        return Math.max(layout.getLineBottom(lineCount - 1), 0);
    }

    private static int resolveVisibleLineCount(Layout layout, int maxLines) {
        if (layout == null) {
            return 0;
        }
        int lineCount = layout.getLineCount();
        if (maxLines < Integer.MAX_VALUE) {
            lineCount = Math.min(lineCount, maxLines);
        }
        return Math.max(lineCount, 0);
    }

    private static int resolveMeasuredSizePx(int desiredSizePx, int constrainedSizePx, int mode) {
        switch (mode) {
            case MeasurementSupport.MODE_EXACTLY:
                return Math.max(constrainedSizePx, 0);
            case MeasurementSupport.MODE_AT_MOST:
                return constrainedSizePx > 0
                        ? Math.min(Math.max(desiredSizePx, 0), constrainedSizePx)
                        : 0;
            case MeasurementSupport.MODE_UNDEFINED:
            default:
                return Math.max(desiredSizePx, 0);
        }
    }

    /**
     * Aligns Yoga's content-width constraint with the actual TextView content width at render time:
     * reconstructs borderBox (content + raw A2UI padding + border), rounds to whole A2UI matching
     * Yoga (EXACTLY: ceil, AT_MOST: floor), converts to integer px, and subtracts rounded padding px.
     */
    static float resolveEffectiveMaxWidth(Context context,
                                          JSONObject styles,
                                          float maxWidthA2ui,
                                          int widthMode,
                                          int pageDirection) {
        if (context == null
                || (widthMode != MeasurementSupport.MODE_EXACTLY && widthMode != MeasurementSupport.MODE_AT_MOST)
                || Float.isNaN(maxWidthA2ui) || Float.isInfinite(maxWidthA2ui) || maxWidthA2ui <= 0f) {
            return maxWidthA2ui;
        }
        Map<String, Object> styleMap = toMap(styles);
        float[] pad = resolveHorizontalPaddingA2ui(styleMap, pageDirection);
        float border = parseA2uiLength(styleMap == null ? null : styleMap.get("border-width"));
        float borderBoxA2ui = maxWidthA2ui + pad[0] + pad[1] + border * 2f;
        double nearest = Math.rint(borderBoxA2ui);
        double ulpTolerance = Math.ulp(borderBoxA2ui) * 4.0; // a few float additions at most
        int borderBoxRoundedA2ui = Math.abs(borderBoxA2ui - nearest) <= ulpTolerance
                ? (int) nearest
                : (int) (widthMode == MeasurementSupport.MODE_EXACTLY
                        ? Math.ceil(borderBoxA2ui) : Math.floor(borderBoxA2ui));
        int contentWidthPx = Math.max(
                StyleHelper.standardUnitToPx(context, borderBoxRoundedA2ui)
                        - StyleHelper.standardUnitToPx(context, pad[0])
                        - StyleHelper.standardUnitToPx(context, pad[1]), 0);
        return StyleHelper.pxToA2ui(context, contentWidthPx);
    }

    private static float[] resolveHorizontalPaddingA2ui(Map<String, Object> styles, int pageDirection) {
        float[] lr = {0f, 0f};
        if (styles == null || styles.isEmpty()) {
            return lr;
        }
        boolean rtl = TextDirectionSupport.isRtl(pageDirection);
        applyPaddingShorthand(styles.get("padding"), false, rtl, lr);
        if (styles.containsKey("padding-left")) lr[0] = parseA2uiLength(styles.get("padding-left"));
        if (styles.containsKey("padding-right")) lr[1] = parseA2uiLength(styles.get("padding-right"));
        applyPaddingShorthand(styles.get("padding-inline"), true, rtl, lr);
        if (styles.get("padding-inline-start") != null) {
            lr[rtl ? 1 : 0] = parseA2uiLength(styles.get("padding-inline-start"));
        }
        if (styles.get("padding-inline-end") != null) {
            lr[rtl ? 0 : 1] = parseA2uiLength(styles.get("padding-inline-end"));
        }
        return lr;
    }

    private static void applyPaddingShorthand(Object raw, boolean inline, boolean rtl, float[] lr) {
        if (raw == null) return;
        String shorthand = String.valueOf(raw).trim();
        if (shorthand.isEmpty() || shorthand.equalsIgnoreCase("null")) return;
        EdgeInsetsValue insets = inline
                ? AGenUI.nativeParseInlineEdgeInsets(shorthand, rtl)
                : AGenUI.nativeParseEdgeInsets(shorthand);
        if (insets != null) {
            lr[0] = resolveSideA2ui(insets.left);
            lr[1] = resolveSideA2ui(insets.right);
        }
    }

    private static float resolveSideA2ui(EdgeInsetsValue.EdgeInsetSide side) {
        if (side == null || side.isCalc) return 0f;
        return side.unit == EdgeInsetsValue.EdgeInsetSide.UNIT_PX ? Math.max(side.value, 0f) : 0f;
    }

    private static float parseA2uiLength(Object value) {
        Float parsed = MeasurementSupport.parseA2uiDimension(value);
        if (parsed == null || Float.isNaN(parsed) || Float.isInfinite(parsed)) {
            return 0f;
        }
        return Math.max(parsed, 0f);
    }

    private static int resolveConstraintPx(Context context, float maxSize) {
        if (Float.isNaN(maxSize) || Float.isInfinite(maxSize)) {
            return 0;
        }
        return Math.max(Math.round(StyleHelper.standardUnitToPx(context, maxSize)), 0);
    }
}
