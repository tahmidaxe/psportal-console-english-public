package cn.axi.psportal;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;

/**
 * Zero-dependency PS Portal monochrome charcoal x iOS 26/27 "Liquid Glass" renderer
 * powered by Android 13+ AGSL RuntimeShader (with GradientDrawable fallback on older APIs).
 *
 * Uses a deliberate "quiet at rest, crystalline on focus" visual hierarchy:
 * - quietTile(): ultra-light translucent flat tile for unfocused sidebar rows (zero visual clutter)
 * - subtleCard(): paper-thin frosted glass card with hairline top-left Fresnel sheen
 * - floatingPill(): crisp floating glass capsule for top status bar / primary triggers
 * - card(..., focused=true): luminous PlayStation-white crystal focus ring & soft inner frost
 */
final class LiquidGlassDrawable extends Drawable {

    private static final String GLASS_CARD_AGSL =
            "uniform float2 uSize;\n" +
            "uniform float uRadius;\n" +
            "uniform float4 uTint;\n" +
            "uniform float4 uGlow;\n" +
            "uniform float uFocused;\n" +
            "uniform float uIntensity;\n" +
            "\n" +
            "float sdRoundedBox(float2 p, float2 b, float r) {\n" +
            "    float2 q = abs(p) - b + float2(r);\n" +
            "    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n" +
            "}\n" +
            "\n" +
            "float2 boxNormal(float2 p, float2 b, float r) {\n" +
            "    float e = 1.0;\n" +
            "    float dx = sdRoundedBox(p + float2(e, 0.0), b, r) - sdRoundedBox(p - float2(e, 0.0), b, r);\n" +
            "    float dy = sdRoundedBox(p + float2(0.0, e), b, r) - sdRoundedBox(p - float2(0.0, e), b, r);\n" +
            "    float2 g = float2(dx, dy);\n" +
            "    return g / max(length(g), 1e-4);\n" +
            "}\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 halfSize = uSize * 0.5;\n" +
            "    float r = min(uRadius, min(halfSize.x, halfSize.y));\n" +
            "    float2 p = fragCoord - halfSize;\n" +
            "    float d = sdRoundedBox(p, halfSize - float2(0.5), r);\n" +
            "    float mask = smoothstep(0.8, -0.65, d);\n" +
            "    if (mask <= 0.001) return half4(0.0);\n" +
            "\n" +
            "    float2 uv = fragCoord / max(uSize, float2(1.0));\n" +
            "    float2 n = boxNormal(p, halfSize - float2(0.5), r);\n" +
            "\n" +
            "    // Clean studio light from top-left for thin crystal Fresnel highlight\n" +
            "    float2 lightDir = normalize(float2(-0.52, -0.85));\n" +
            "    float rimDot = dot(n, lightDir);\n" +
            "    float topLeftSpec = pow(clamp(rimDot * 0.5 + 0.5, 0.0, 1.0), 2.4);\n" +
            "    float botRightRim = pow(clamp(-rimDot * 0.5 + 0.5, 0.0, 1.0), 3.4);\n" +
            "\n" +
            "    // Weightless translucent glass body (no heavy bottom darkening)\n" +
            "    float3 body = uTint.rgb;\n" +
            "    float bodyAlpha = uTint.a;\n" +
            "\n" +
            "    // Whisper-thin top-edge optical kiss (stronger only on floating pills & focused state)\n" +
            "    float topKiss = smoothstep(0.28, 0.0, uv.y) * (0.045 * uIntensity + 0.065 * uFocused);\n" +
            "    body = mix(body, float3(1.0), clamp(topKiss * 1.4, 0.0, 0.45));\n" +
            "    bodyAlpha += topKiss * 0.45;\n" +
            "\n" +
            "    // Subtle inner crystalline mist when focused\n" +
            "    float focusInner = smoothstep(-14.0, -1.0, d) * uFocused;\n" +
            "    body = mix(body, uGlow.rgb, focusInner * 0.35);\n" +
            "    bodyAlpha += focusInner * 0.10;\n" +
            "\n" +
            "    // Ultra-crisp hairline Fresnel rim (1.0px subtle at rest, 1.95px luminous white on focus)\n" +
            "    float borderW = mix(1.0, 1.95, uFocused);\n" +
            "    float rimBand = smoothstep(-borderW - 0.85, -borderW * 0.3, d) * smoothstep(0.55, -0.35, d);\n" +
            "    float normalRimAlpha = (0.08 + 0.24 * topLeftSpec + 0.06 * botRightRim) * uIntensity;\n" +
            "    float3 normalRimColor = mix(float3(0.88, 0.90, 0.94), float3(1.0, 1.0, 1.0), topLeftSpec);\n" +
            "    float3 focusRimColor = mix(uGlow.rgb, float3(1.0, 1.0, 1.0), 0.78 + 0.22 * topLeftSpec);\n" +
            "    float3 rimColor = mix(normalRimColor, focusRimColor, uFocused);\n" +
            "    float rimStrength = mix(normalRimAlpha, 0.92, uFocused);\n" +
            "    float rimContrib = clamp(rimBand * rimStrength, 0.0, 1.0);\n" +
            "\n" +
            "    float outAlpha = clamp(bodyAlpha + rimContrib * (1.0 - bodyAlpha), 0.0, 0.98) * mask;\n" +
            "    float3 finalRgb = mix(body, rimColor, rimContrib / max(bodyAlpha + rimContrib, 1e-4));\n" +
            "    return half4(half3(clamp(finalRgb, 0.0, 1.0) * outAlpha), half(outAlpha));\n" +
            "}\n";

    private static final String AMBIENT_BACKDROP_AGSL =
            "uniform float2 uSize;\n" +
            "\n" +
            "float hash21(float2 p) {\n" +
            "    p = fract(p * float2(123.34, 456.21));\n" +
            "    p += dot(p, p + 45.32);\n" +
            "    return fract(p.x * p.y);\n" +
            "}\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 uv = fragCoord / max(uSize, float2(1.0));\n" +
            "    float aspect = uSize.x / max(uSize.y, 1.0);\n" +
            "\n" +
            "    // Official PS Portal neutral charcoal / obsidian base\n" +
            "    float3 col = mix(float3(0.086, 0.090, 0.102), float3(0.054, 0.056, 0.064), uv.y);\n" +
            "\n" +
            "    // Soft monochrome silver-graphite mist (airy depth without heavy color cast)\n" +
            "    float2 d1 = (uv - float2(0.18, 0.10)) * float2(aspect, 1.0);\n" +
            "    col += float3(0.19, 0.20, 0.23) * exp(-dot(d1, d1) * 1.9) * 0.34;\n" +
            "\n" +
            "    float2 d2 = (uv - float2(0.80, 0.16)) * float2(aspect, 1.0);\n" +
            "    col += float3(0.16, 0.17, 0.20) * exp(-dot(d2, d2) * 2.2) * 0.24;\n" +
            "\n" +
            "    float2 d3 = (uv - float2(0.68, 0.88)) * float2(aspect, 1.0);\n" +
            "    col += float3(0.14, 0.145, 0.165) * exp(-dot(d3, d3) * 2.0) * 0.22;\n" +
            "\n" +
            "    // Micro dither to prevent 8-bit LCD banding\n" +
            "    float grain = (hash21(fragCoord) - 0.5) * 0.006;\n" +
            "    col = clamp(col + grain, 0.0, 1.0);\n" +
            "    return half4(half3(col), 1.0);\n" +
            "}\n";

    private static final String DRAWER_GLASS_AGSL =
            "uniform float2 uSize;\n" +
            "\n" +
            "half4 main(float2 fragCoord) {\n" +
            "    float2 uv = fragCoord / max(uSize, float2(1.0));\n" +
            "\n" +
            "    // Official PS Portal charcoal-obsidian frosted drawer\n" +
            "    float3 base = mix(float3(0.106, 0.110, 0.122), float3(0.072, 0.075, 0.084), uv.y);\n" +
            "\n" +
            "    // Whisper-soft top silver studio lift\n" +
            "    float topMist = smoothstep(0.32, 0.0, uv.y) * 0.032;\n" +
            "    base += float3(topMist);\n" +
            "\n" +
            "    // Refined 1px silver-platinum left crystal hairline edge\n" +
            "    float xPx = fragCoord.x;\n" +
            "    float leftBevel = exp(-xPx * 0.22) * 0.035;\n" +
            "    float leftHairline = smoothstep(1.4, 0.3, xPx) * (0.20 + 0.14 * (1.0 - uv.y));\n" +
            "    base += float3(leftBevel);\n" +
            "    base = mix(base, float3(0.95, 0.96, 0.98), clamp(leftHairline, 0.0, 0.36));\n" +
            "\n" +
            "    // Clean 94% frosted opacity avoids background text ghosting behind top status bar\n" +
            "    float a = clamp(0.94 + 0.03 * uv.y + leftHairline * 0.04, 0.0, 0.98);\n" +
            "    return half4(half3(clamp(base, 0.0, 1.0) * a), half(a));\n" +
            "}\n";

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int tintColor;
    private final int glowColor;
    private final float radiusPx;
    private final boolean focused;
    private final float intensity;
    private RuntimeShader shader;
    private Drawable fallbackDrawable;

    LiquidGlassDrawable(int tintColor, int glowColor, float radiusPx, boolean focused, float intensity) {
        this.tintColor = tintColor;
        this.glowColor = glowColor;
        this.radiusPx = radiusPx;
        this.focused = focused;
        this.intensity = intensity;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                shader = new RuntimeShader(GLASS_CARD_AGSL);
                paint.setShader(shader);
            } catch (Throwable ignored) {
                shader = null;
            }
        }
        if (shader == null) {
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(tintColor);
            gd.setCornerRadius(radiusPx);
            if (focused) {
                gd.setStroke(4, glowColor);
            } else if (intensity > 0.05f) {
                gd.setStroke(1, Color.parseColor("#26FFFFFF"));
            }
            fallbackDrawable = gd;
        }
    }

    /** Whisper-light borderless translucent tile (for unfocused sidebar rows). */
    static Drawable quietTile(int tintColor, float radiusPx) {
        return new LiquidGlassDrawable(tintColor, Color.WHITE, radiusPx, false, 0.0f);
    }

    /** Paper-thin frosted glass card with subtle hairline sheen (for unfocused home cards). */
    static Drawable subtleCard(int tintColor, float radiusPx) {
        return new LiquidGlassDrawable(tintColor, Color.WHITE, radiusPx, false, 0.36f);
    }

    /** Crisp floating glass capsule (for top status pill, quick menu button, modals). */
    static Drawable floatingPill(int tintColor, float radiusPx) {
        return new LiquidGlassDrawable(tintColor, Color.WHITE, radiusPx, false, 0.72f);
    }

    /** Full Liquid Glass card with optional luminous PlayStation-white crystal focus ring. */
    static Drawable card(int tintColor, int glowColor, float radiusPx, boolean focused) {
        return new LiquidGlassDrawable(tintColor, glowColor, radiusPx, focused, focused ? 1.0f : 0.45f);
    }

    static Drawable ambientBackdrop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                return new SimpleAgslDrawable(AMBIENT_BACKDROP_AGSL, PixelFormat.OPAQUE);
            } catch (Throwable ignored) {
            }
        }
        return new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[] { Color.parseColor("#1B1D22"), Color.parseColor("#121317"), Color.parseColor("#0E0F12") });
    }

    static Drawable drawerPanel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                return new SimpleAgslDrawable(DRAWER_GLASS_AGSL, PixelFormat.TRANSLUCENT);
            } catch (Throwable ignored) {
            }
        }
        return new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { Color.parseColor("#F01A1B20"), Color.parseColor("#F5121317") });
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        int w = b.width();
        int h = b.height();
        if (w <= 0 || h <= 0) {
            return;
        }
        if (shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shader.setFloatUniform("uSize", (float) w, (float) h);
            shader.setFloatUniform("uRadius", radiusPx);
            shader.setFloatUniform(
                    "uTint",
                    Color.red(tintColor) / 255f,
                    Color.green(tintColor) / 255f,
                    Color.blue(tintColor) / 255f,
                    Color.alpha(tintColor) / 255f);
            shader.setFloatUniform(
                    "uGlow",
                    Color.red(glowColor) / 255f,
                    Color.green(glowColor) / 255f,
                    Color.blue(glowColor) / 255f,
                    1.0f);
            shader.setFloatUniform("uFocused", focused ? 1.0f : 0.0f);
            shader.setFloatUniform("uIntensity", intensity);
            canvas.save();
            canvas.translate(b.left, b.top);
            canvas.drawRect(0f, 0f, (float) w, (float) h, paint);
            canvas.restore();
        } else if (fallbackDrawable != null) {
            fallbackDrawable.setBounds(b);
            fallbackDrawable.draw(canvas);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
        if (fallbackDrawable != null) {
            fallbackDrawable.setAlpha(alpha);
        }
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
        if (fallbackDrawable != null) {
            fallbackDrawable.setColorFilter(colorFilter);
        }
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private static final class SimpleAgslDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RuntimeShader shader;
        private final int opacity;

        SimpleAgslDrawable(String agsl, int opacity) {
            this.opacity = opacity;
            this.shader = new RuntimeShader(agsl);
            this.paint.setShader(shader);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            int w = b.width();
            int h = b.height();
            if (w <= 0 || h <= 0) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                shader.setFloatUniform("uSize", (float) w, (float) h);
                canvas.save();
                canvas.translate(b.left, b.top);
                canvas.drawRect(0f, 0f, (float) w, (float) h, paint);
                canvas.restore();
            }
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return opacity;
        }
    }
}
