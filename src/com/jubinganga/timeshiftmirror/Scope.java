package com.jubinganga.timeshiftmirror;

import android.content.Context;
import android.graphics.Typeface;

/**
 * The "Scope" palette with the "plated" skin, as used by Musclog: near-black charcoal
 * surfaces, a restrained lime accent, 2 dp outlines, hard offset plates under every
 * surface and heavy italic Rubik for numbers and headings.
 *
 * The tones are the values Musclog's theme.skin.js derives for Scope in dark mode, so
 * a surface here pairs fill / plate / ink / outline exactly like it does there.
 */
final class Scope {
    private Scope() {}

    // ---- raw palette ----------------------------------------------------
    static final int TEXT_PRIMARY   = 0xFFEFEFEF;
    static final int TEXT_SECONDARY = 0xFF9A9A9A;
    static final int HAIRLINE       = 0xFF2A2A2A;
    static final int LIME           = 0xFFC8F736;
    static final int ERROR          = 0xFFE8674F;

    /** A plated surface's colours. */
    static final class Tone {
        final int fill, plate, ink, inkSoft, outline;

        Tone(int fill, int plate, int ink, int inkSoft, int outline) {
            this.fill = fill;
            this.plate = plate;
            this.ink = ink;
            this.inkSoft = inkSoft;
            this.outline = outline;
        }
    }

    /** Cards and panels: charcoal with an olive plate. */
    static final Tone DARK = new Tone(0xFF131313, 0xFF404B1E, 0xFFEFEFEF, 0xFF9A9A9A, 0xFF8A8A8A);
    /** Controls sitting on a DARK surface: one step lighter. */
    static final Tone PAPER = new Tone(0xFF1E1E1E, 0xFF404B1E, 0xFFEFEFEF, 0xFFC5C5C5, 0xFF8A8A8A);
    /** The lime accent: switched-on controls and the slider thumb. */
    static final Tone PRIMARY = new Tone(0xFFC8F736, 0xFF4F6511, 0xFF0A0A0A, 0xFF303913, 0xFF0A0A0A);
    /** Problem cards: the DARK tone with an error outline. */
    static final Tone PROBLEM = new Tone(0xFF131313, 0xFF4A241D, 0xFFEFEFEF, 0xFFC5C5C5, ERROR);

    // ---- geometry (dp) --------------------------------------------------
    static final float OUTLINE = 2f;
    static final float PLATE_SM = 4f;
    static final float PLATE_MD = 6f;

    private static Typeface display;

    /** Heavy italic display face for numbers and headings; falls back to the system bold italic. */
    static Typeface display(Context ctx) {
        if (display == null) {
            try {
                display = Typeface.createFromAsset(ctx.getAssets(), "fonts/Rubik-ExtraBoldItalic.ttf");
            } catch (RuntimeException e) {
                display = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC);
            }
        }
        return display;
    }

    static float dp(Context ctx, float v) {
        return v * ctx.getResources().getDisplayMetrics().density;
    }
}
