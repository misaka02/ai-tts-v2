package com.aitts.v2.reader

import com.aitts.v2.reader.model.ReaderFontFamily
import com.aitts.v2.reader.model.ReaderImageFilter
import com.aitts.v2.reader.model.ReaderSettings
import com.aitts.v2.reader.model.ReaderTextAlign

/**
 * Generates idempotent, class-agnostic CSS + computed-style JS overrides for Readium WebViews
 * across arbitrary EPUB 2/3 publishers without sample-book hardcoded class selectors.
 */
object ReadiumCssOverrideInjector {

    fun buildOverrideCss(
        settings: ReaderSettings,
        resolvedTextHex: String,
        resolvedBgHex: String,
        hasCustomFont: Boolean
    ): String {
        val sb = StringBuilder()
        val fontStack = resolveFontStack(settings.fontFamily, hasCustomFont)
        val weight = settings.fontWeight.coerceIn(300, 700)
        val headingWeight = (weight + 200).coerceIn(600, 900)
        val isDarkBg = isDarkHexColor(resolvedBgHex)

        sb.append("html, body { background-color: $resolvedBgHex !important; color: $resolvedTextHex !important; }\n")
        sb.append("h1, h2, h3, h4, h5, h6 { color: $resolvedTextHex; }\n")
        if (isDarkBg) {
            sb.append("section, article, div, p, li, blockquote, pre, table, tr, td { background-color: transparent !important; }\n")
            sb.append("body, section, article, div, p, li, td, th, dd, dt, blockquote { color: $resolvedTextHex !important; }\n")
            sb.append("span { color: inherit; } a { color: #7AB8F5; }\n")
        }
        if (weight != 400) {
            sb.append("body, p, div, li, dd { font-weight: $weight !important; }\n")
            sb.append("h1, h2, h3, h4, h5, h6 { font-weight: $headingWeight !important; }\n")
        }

        if (hasCustomFont) {
            sb.append("body, p, div, li, dd, h1, h2, h3, h4, rt { font-family: $fontStack !important; }\n")
        } else if (!settings.publisherStyles) {
            sb.append("body, p, div, li, dd, h1, h2, h3, h4 { font-family: $fontStack !important; }\n")
        }

        if (!settings.publisherStyles) {
            appendBodyTypographyCss(sb, settings)
        }
        appendLayoutAndFilterCss(sb, settings)
        return sb.toString()
    }

    private fun appendBodyTypographyCss(sb: StringBuilder, settings: ReaderSettings) {
        val lh = "%.2f".format(java.util.Locale.US, settings.lineHeightMultiplier.coerceIn(1.1f, 2.5f))
        sb.append("body, p, div, li { line-height: $lh !important; }\n")
        if (settings.letterSpacingEm > 0.005f) {
            val ls = "%.2f".format(java.util.Locale.US, settings.letterSpacingEm.coerceIn(0f, 0.5f))
            sb.append("body, p, div, li, span { letter-spacing: ${ls}em !important; }\n")
        }
        if (settings.wordSpacingEm > 0.005f) {
            val ws = "%.2f".format(java.util.Locale.US, settings.wordSpacingEm.coerceIn(0f, 0.6f))
            sb.append("body, p, div, li, span { word-spacing: ${ws}em !important; }\n")
        }
        val indent = "%.1f".format(java.util.Locale.US, settings.effectiveIndentEm().coerceIn(0f, 3f))
        val pSpace = settings.paragraphSpacingDp.toInt().coerceIn(0, 40)
        sb.append(
            "p:not([data-aitts-media]) { text-indent: ${indent}em !important; " +
                "margin-top: ${pSpace}px !important; margin-bottom: ${pSpace}px !important; }\n"
        )
        sb.append("figure p, figcaption, p[data-aitts-media] { text-indent: 0 !important; }\n")

        val alignCss = when (settings.textAlign) {
            ReaderTextAlign.START -> "left"
            ReaderTextAlign.JUSTIFY -> "justify"
            ReaderTextAlign.CENTER -> "center"
            ReaderTextAlign.AUTO -> null
        }
        if (alignCss != null) {
            sb.append("body, p, li { text-align: $alignCss !important; }\n")
        }
        if (settings.hyphens) {
            sb.append("body, p, div { -webkit-hyphens: auto !important; hyphens: auto !important; }\n")
        }
    }

    private fun appendLayoutAndFilterCss(sb: StringBuilder, settings: ReaderSettings) {
        if (settings.verticalText) {
            sb.append("html, body { writing-mode: vertical-rl !important; -webkit-writing-mode: vertical-rl !important; }\n")
        } else {
            sb.append("html, body { writing-mode: horizontal-tb !important; -webkit-writing-mode: horizontal-tb !important; }\n")
            sb.append("img { max-width: 100% !important; max-height: 92vh !important; height: auto !important; object-fit: contain; }\n")
            sb.append("svg { max-width: 100% !important; max-height: 95vh !important; }\n")
        }
        when (settings.nightImageFilter) {
            ReaderImageFilter.DARKEN ->
                sb.append("img, svg image { -webkit-filter: brightness(0.76) !important; filter: brightness(0.76) !important; }\n")
            ReaderImageFilter.INVERT ->
                sb.append("img, svg image { -webkit-filter: invert(100%) !important; filter: invert(100%) !important; }\n")
            ReaderImageFilter.NONE -> Unit
        }
    }

    private fun isDarkHexColor(hex: String): Boolean {
        val clean = hex.trim().removePrefix("#")
        val rgb = clean.takeLast(6).toLongOrNull(16)?.toInt() ?: return false
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val lum = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
        return lum < 0.35
    }

    private fun resolveFontStack(family: ReaderFontFamily, hasCustomFont: Boolean): String {
        if (hasCustomFont) return "\"AiTtsCustomFont\", \"Noto Sans CJK SC\", sans-serif"
        return when (family) {
            ReaderFontFamily.SERIF -> "\"Noto Serif CJK SC\", \"Source Han Serif SC\", \"Songti SC\", \"STSong\", serif"
            ReaderFontFamily.SANS -> "\"Noto Sans CJK SC\", \"PingFang SC\", \"MiSans\", \"HarmonyOS Sans SC\", sans-serif"
            ReaderFontFamily.MONOSPACE -> "\"Noto Sans Mono CJK SC\", \"JetBrains Mono\", monospace"
        }
    }

    fun buildInjectScript(
        css: String,
        hasCustomFont: Boolean,
        fontToken: String,
        scriptConvertMode: Int,
        verticalText: Boolean = false
    ): String {
        val quotedCss = jsQuote(css)
        val quotedToken = jsQuote(fontToken)
        return """
        (function() {
          var styleId = 'aitts-user-override';
          var st = document.getElementById(styleId);
          var changed = false;
          if (!st) {
            st = document.createElement('style');
            st.id = styleId;
            (document.head || document.documentElement).appendChild(st);
            changed = true;
          }
          var nextCss = $quotedCss;
          if (st.textContent !== nextCss) { st.textContent = nextCss; changed = true; }
          var mps = document.querySelectorAll('p');
          for (var mp = 0; mp < Math.min(mps.length, 3000); mp++) {
            var pEl = mps[mp];
            if (pEl.querySelector && pEl.querySelector('img, svg') && (pEl.textContent || '').trim().length === 0) {
              if (!pEl.dataset.aittsMedia) { pEl.dataset.aittsMedia = '1'; changed = true; }
            }
          }
          ${buildWritingModeNormalizeJs(verticalText)}
          ${buildFontAndScriptJs(hasCustomFont, quotedToken, scriptConvertMode)}
          if (changed && window.requestAnimationFrame) {
            window.requestAnimationFrame(function() { window.dispatchEvent(new Event('resize')); });
          }
        })();
        """.trimIndent()
    }

    private fun buildWritingModeNormalizeJs(verticalText: Boolean): String = """
        var wantVert = ${if (verticalText) "true" else "false"};
        if (!wantVert && document.body && window.getComputedStyle) {
          var roots = [document.documentElement, document.body];
          var all = document.body.getElementsByTagName('*');
          var lim = Math.min(all.length, 6000);
          for (var i = 0; i < lim + 2; i++) {
            var el = i < 2 ? roots[i] : all[i - 2];
            if (!el || !el.style) continue;
            var cs = window.getComputedStyle(el);
            var wm = cs ? (cs.writingMode || '') : '';
            if (wm.indexOf('vertical') === 0 || wm.indexOf('sideways') === 0) {
              if (!el.dataset.aittsWm) {
                el.dataset.aittsWm = el.style.getPropertyValue('writing-mode') || '__none__';
              }
              el.style.setProperty('writing-mode', 'horizontal-tb', 'important');
              el.style.setProperty('-webkit-writing-mode', 'horizontal-tb', 'important');
              changed = true;
            }
          }
          var bks = document.querySelectorAll('h1,h2,h3,h4,h5,h6,p,div,li,section,blockquote');
          var bLim = Math.min(bks.length, 4000);
          for (var j = 0; j < bLim; j++) {
            var bel = bks[j];
            var bcs = window.getComputedStyle(bel);
            var ti = parseFloat(bcs.textIndent) || 0;
            var pl = parseFloat(bcs.paddingLeft) || 0;
            var ml = parseFloat(bcs.marginLeft) || 0;
            if (ti < -2 && pl < (-ti - 2)) {
              if (!bel.dataset.aittsOrigTi) bel.dataset.aittsOrigTi = bel.style.getPropertyValue('text-indent') || '__none__';
              bel.style.setProperty('text-indent', '0px', 'important');
              changed = true;
            }
            if (ml < -2 && pl < (-ml - 2)) {
              if (!bel.dataset.aittsOrigMl) bel.dataset.aittsOrigMl = bel.style.getPropertyValue('margin-left') || '__none__';
              bel.style.setProperty('margin-left', '0px', 'important');
              changed = true;
            }
          }
        } else if (wantVert) {
          var wNodes = document.querySelectorAll('[data-aitts-wm]');
          for (var w = 0; w < wNodes.length; w++) {
            var wel = wNodes[w];
            var prevW = wel.dataset.aittsWm;
            if (prevW === '__none__') {
              wel.style.removeProperty('writing-mode');
              wel.style.removeProperty('-webkit-writing-mode');
            } else {
              wel.style.setProperty('writing-mode', prevW);
              wel.style.setProperty('-webkit-writing-mode', prevW);
            }
            delete wel.dataset.aittsWm;
            changed = true;
          }
          var tNodes = document.querySelectorAll('[data-aitts-orig-ti]');
          for (var t = 0; t < tNodes.length; t++) {
            var tel = tNodes[t];
            var pt = tel.dataset.aittsOrigTi;
            if (pt === '__none__') tel.style.removeProperty('text-indent'); else tel.style.setProperty('text-indent', pt);
            delete tel.dataset.aittsOrigTi;
            changed = true;
          }
          var mNodes = document.querySelectorAll('[data-aitts-orig-ml]');
          for (var m = 0; m < mNodes.length; m++) {
            var mel = mNodes[m];
            var pm = mel.dataset.aittsOrigMl;
            if (pm === '__none__') mel.style.removeProperty('margin-left'); else mel.style.setProperty('margin-left', pm);
            delete mel.dataset.aittsOrigMl;
            changed = true;
          }
        }
    """.trimIndent()

    private fun buildFontAndScriptJs(
        hasCustomFont: Boolean,
        quotedToken: String,
        scriptConvertMode: Int
    ): String = """
        var needCustom = ${if (hasCustomFont) "true" else "false"};
        var token = $quotedToken;
        if (needCustom && window.__aittsFontToken !== token && window.AiTtsReaderBridge && window.AiTtsReaderBridge.getCustomFontBase64) {
          try {
            var b64 = window.AiTtsReaderBridge.getCustomFontBase64();
            if (b64 && b64.length > 0) {
              var bin = atob(b64);
              var bytes = new Uint8Array(bin.length);
              for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
              var face = new FontFace('AiTtsCustomFont', bytes);
              face.load().then(function(loaded) {
                document.fonts.add(loaded);
                window.__aittsFontToken = token;
              });
            }
          } catch (e) {}
        }
        var mode = $scriptConvertMode;
        if (window.__aittsScriptMode !== mode && document.body) {
          window.__aittsScriptMode = mode;
          if (window.AiTtsReaderBridge && window.AiTtsReaderBridge.convertScript) {
            var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, null, false);
            var node;
            while ((node = walker.nextNode())) {
              var pTag = node.parentNode ? node.parentNode.tagName : '';
              if (pTag === 'SCRIPT' || pTag === 'STYLE') continue;
              if (node.__aittsOrig === undefined) node.__aittsOrig = node.nodeValue;
              node.nodeValue = mode === 0 ? node.__aittsOrig : window.AiTtsReaderBridge.convertScript(node.__aittsOrig, mode);
            }
          }
          changed = true;
        }
    """.trimIndent()

    private fun jsQuote(raw: String): String {
        val sb = StringBuilder(raw.length + 16).append('"')
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }
}
