package com.amap.agenui.render.measurement;

import android.content.Context;
import android.content.res.Resources;
import android.util.DisplayMetrics;

import com.amap.agenui.render.style.StyleHelper;
import com.amap.agenui.render.style.TextDirectionSupport;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link TextMeasurer#resolveEffectiveMaxWidth(Context, JSONObject, float, int, int)}.
 */
public class TextMeasurerRoundingTest {

    private static Context mockContextWithDensity(float density) {
        Context ctx = mock(Context.class);
        Resources res = mock(Resources.class);
        DisplayMetrics dm = new DisplayMetrics();
        dm.density = density;
        when(ctx.getResources()).thenReturn(res);
        when(res.getDisplayMetrics()).thenReturn(dm);
        return ctx;
    }

    @Test
    public void originalRepro_pad8And9_atDensity275_yields438px() throws Exception {
        Context ctx = mockContextWithDensity(2.75f);
        JSONObject styles = new JSONObject();
        styles.put("padding-left", "8px");
        styles.put("padding-right", "9px");

        // borderBox = 318 + 8 + 9 = 335 a2ui -> 461px; padPx = 11 + 12 = 23px; content = 438px
        float effective = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.LTR);
        assertEquals(438, StyleHelper.standardUnitToPx(ctx, effective));
    }

    @Test
    public void counterexample_pad10And11_atDensity275_yields437pxWithoutRoundTripDrift() throws Exception {
        Context ctx = mockContextWithDensity(2.75f);
        JSONObject styles = new JSONObject();
        styles.put("padding-left", "10px");
        styles.put("padding-right", "11px");

        // borderBox = 318 + 10 + 11 = 339 a2ui -> 466px; padPx = 14 + 15 = 29px; content = 437px
        float effective = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.LTR);
        assertEquals(437, StyleHelper.standardUnitToPx(ctx, effective));
    }

    @Test
    public void logicalPaddingInlineLonghands_respectLtrAndRtl() throws Exception {
        Context ctx = mockContextWithDensity(2.75f);
        JSONObject styles = new JSONObject();
        styles.put("padding-inline-start", "10px");
        styles.put("padding-inline-end", "11px");

        float ltr = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.LTR);
        float rtl = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.RTL);
        assertEquals(437, StyleHelper.standardUnitToPx(ctx, ltr));
        assertEquals(437, StyleHelper.standardUnitToPx(ctx, rtl));

        // Override inline-start=8, inline-end=9 in RTL: right=8, left=9 -> 335 a2ui -> 461 - 11 - 12 = 438px
        styles.put("padding-inline-start", "8px");
        styles.put("padding-inline-end", "9px");
        float rtlOverridden = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.RTL);
        assertEquals(438, StyleHelper.standardUnitToPx(ctx, rtlOverridden));
    }

    @Test
    public void fractionalBorderBox_exactlyCeils_atMostFloors() throws Exception {
        Context ctx = mockContextWithDensity(2.75f);
        JSONObject styles = new JSONObject();
        styles.put("padding-left", "10px");
        styles.put("padding-right", "11px");

        // borderBox = 318.4 + 10 + 11 = 339.4
        // EXACTLY -> ceil 340 a2ui (468px) - 29px = 439px
        float exact = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318.4f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.LTR);
        assertEquals(439, StyleHelper.standardUnitToPx(ctx, exact));

        // AT_MOST -> floor 339 a2ui (466px) - 29px = 437px
        float atMost = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318.4f, MeasurementSupport.MODE_AT_MOST, TextDirectionSupport.LTR);
        assertEquals(437, StyleHelper.standardUnitToPx(ctx, atMost));
    }

    @Test
    public void borderWidth_includedInBorderBoxOnly() throws Exception {
        Context ctx = mockContextWithDensity(2.75f);
        JSONObject styles = new JSONObject();
        styles.put("padding-left", "10px");
        styles.put("padding-right", "11px");
        styles.put("border-width", "2px");

        // borderBox = 314 + 10 + 11 + 4 = 339 a2ui -> 466px; padPx = 29px; content = 437px
        float effective = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 314f, MeasurementSupport.MODE_EXACTLY, TextDirectionSupport.LTR);
        assertEquals(437, StyleHelper.standardUnitToPx(ctx, effective));
    }

    @Test
    public void undefinedMode_returnsOriginalMaxWidth() throws Exception {
        Context ctx = mockContextWithDensity(2.75f);
        JSONObject styles = new JSONObject();
        styles.put("padding-left", "10px");
        styles.put("padding-right", "11px");

        float effective = TextMeasurer.resolveEffectiveMaxWidth(
                ctx, styles, 318f, MeasurementSupport.MODE_UNDEFINED, TextDirectionSupport.LTR);
        assertEquals(318f, effective, 1e-4f);
    }
}
