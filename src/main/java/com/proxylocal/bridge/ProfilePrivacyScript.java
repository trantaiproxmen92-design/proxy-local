package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

/**
 * Generates an optional, deterministic per-profile privacy noise script (seeded by profile fingerprintSeed)
 * covering Canvas 2D, WebGL readPixels, AudioContext, and ClientRects while preserving real GPU limits
 * and hardwareConcurrency/deviceMemory consistency across window and WebWorkers.
 */
public final class ProfilePrivacyScript {

    private ProfilePrivacyScript() {
    }

    public static void appendSeededNoiseBlock(StringBuilder js, String seed) {
        String seedJson = JsonCodec.stringify(seed == null ? "0000000000000000" : seed);
        js.append("  try {\n");
        js.append("    const fpSeed = ").append(seedJson).append(";\n");
        js.append("    const makePrng = (salt) => {\n");
        js.append("      const str = fpSeed + ':' + salt;\n");
        js.append("      let h = 1779033703 ^ str.length;\n");
        js.append("      for (let i = 0; i < str.length; i++) {\n");
        js.append("        h = Math.imul(h ^ str.charCodeAt(i), 3432918353);\n");
        js.append("        h = (h << 13) | (h >>> 19);\n");
        js.append("      }\n");
        js.append("      return () => {\n");
        js.append("        h = Math.imul(h ^ (h >>> 16), 2246822507);\n");
        js.append("        h = Math.imul(h ^ (h >>> 13), 3266489909);\n");
        js.append("        return ((h ^= h >>> 16) >>> 0) / 4294967296;\n");
        js.append("      };\n");
        js.append("    };\n");
        js.append("    const perturbRgba = (data, w, h, ns) => {\n");
        js.append("      const totalPx = (data.length >>> 2);\n");
        js.append("      if (totalPx < 16) return;\n");
        js.append("      const rnd = makePrng(ns + ':' + w + 'x' + h);\n");
        js.append("      let touched = 0;\n");
        js.append("      const tries = Math.min(totalPx, 96);\n");
        js.append("      for (let t = 0; t < tries && touched < 6; t++) {\n");
        js.append("        const idx = Math.floor(rnd() * totalPx) * 4;\n");
        js.append("        if (data[idx + 3] === 0) continue;\n");
        js.append("        const ch = Math.floor(rnd() * 3);\n");
        js.append("        const step = rnd() < 0.5 ? -1 : 1;\n");
        js.append("        const cur = data[idx + ch];\n");
        js.append("        data[idx + ch] = cur === 0 ? 1 : (cur === 255 ? 254 : (cur + step));\n");
        js.append("        touched++;\n");
        js.append("      }\n");
        js.append("    };\n");

        // 1. Canvas 2D (consistent across toDataURL, toBlob, and getImageData)
        js.append("    const C2D = globalThis.CanvasRenderingContext2D;\n");
        js.append("    const origGetImg = C2D && C2D.prototype.getImageData;\n");
        js.append("    if (origGetImg) {\n");
        js.append("      const wrappedGetImg = maskNative(({ getImageData(sx, sy, sw, sh, settings) {\n");
        js.append("        const img = origGetImg.apply(this, arguments);\n");
        js.append("        try {\n");
        js.append("          if (img && img.data && img.width >= 8 && img.height >= 8) {\n");
        js.append("            perturbRgba(img.data, img.width, img.height, 'c2d');\n");
        js.append("          }\n");
        js.append("        } catch (_) {}\n");
        js.append("        return img;\n");
        js.append("      } }).getImageData, 'getImageData');\n");
        js.append("      Object.defineProperty(C2D.prototype, 'getImageData', { value: wrappedGetImg, writable: true, configurable: true });\n");
        js.append("    }\n");

        js.append("    const clonePerturbed2d = (canvas) => {\n");
        js.append("      if (!canvas || canvas.width < 8 || canvas.height < 8 || !origGetImg) return null;\n");
        js.append("      const tmp = document.createElement('canvas');\n");
        js.append("      tmp.width = canvas.width;\n");
        js.append("      tmp.height = canvas.height;\n");
        js.append("      const ctx = tmp.getContext('2d');\n");
        js.append("      if (!ctx) return null;\n");
        js.append("      ctx.drawImage(canvas, 0, 0);\n");
        js.append("      const img = origGetImg.call(ctx, 0, 0, tmp.width, tmp.height);\n");
        js.append("      perturbRgba(img.data, tmp.width, tmp.height, 'c2d');\n");
        js.append("      ctx.putImageData(img, 0, 0);\n");
        js.append("      return tmp;\n");
        js.append("    };\n");

        js.append("    const HC = globalThis.HTMLCanvasElement;\n");
        js.append("    if (HC && HC.prototype) {\n");
        js.append("      const origToDataUrl = HC.prototype.toDataURL;\n");
        js.append("      if (origToDataUrl) {\n");
        js.append("        const wrappedDataUrl = maskNative(({ toDataURL() {\n");
        js.append("          try {\n");
        js.append("            const c = clonePerturbed2d(this);\n");
        js.append("            if (c) return origToDataUrl.apply(c, arguments);\n");
        js.append("          } catch (_) {}\n");
        js.append("          return origToDataUrl.apply(this, arguments);\n");
        js.append("        } }).toDataURL, 'toDataURL');\n");
        js.append("        Object.defineProperty(HC.prototype, 'toDataURL', { value: wrappedDataUrl, writable: true, configurable: true });\n");
        js.append("      }\n");
        js.append("      const origToBlob = HC.prototype.toBlob;\n");
        js.append("      if (origToBlob) {\n");
        js.append("        const wrappedBlob = maskNative(({ toBlob() {\n");
        js.append("          try {\n");
        js.append("            const c = clonePerturbed2d(this);\n");
        js.append("            if (c) return origToBlob.apply(c, arguments);\n");
        js.append("          } catch (_) {}\n");
        js.append("          return origToBlob.apply(this, arguments);\n");
        js.append("        } }).toBlob, 'toBlob');\n");
        js.append("        Object.defineProperty(HC.prototype, 'toBlob', { value: wrappedBlob, writable: true, configurable: true });\n");
        js.append("      }\n");
        js.append("    }\n");

        // 2. WebGL readPixels (changes WebGL render hash without altering vendor/renderer/limits)
        js.append("    for (const ctorName of ['WebGLRenderingContext', 'WebGL2RenderingContext']) {\n");
        js.append("      const Gl = globalThis[ctorName];\n");
        js.append("      const origRead = Gl && Gl.prototype && Gl.prototype.readPixels;\n");
        js.append("      if (origRead) {\n");
        js.append("        const wrappedRead = maskNative(({ readPixels(x, y, width, height, format, type, pixels) {\n");
        js.append("          const res = origRead.apply(this, arguments);\n");
        js.append("          try {\n");
        js.append("            if (pixels instanceof Uint8Array && width >= 4 && height >= 4) {\n");
        js.append("              perturbRgba(pixels, width, height, 'gl');\n");
        js.append("            }\n");
        js.append("          } catch (_) {}\n");
        js.append("          return res;\n");
        js.append("        } }).readPixels, 'readPixels');\n");
        js.append("        Object.defineProperty(Gl.prototype, 'readPixels', { value: wrappedRead, writable: true, configurable: true });\n");
        js.append("      }\n");
        js.append("    }\n");

        // 3. AudioContext (idempotent micro-delta via WeakSet)
        js.append("    const patchedChannels = new WeakSet();\n");
        js.append("    const AB = globalThis.AudioBuffer;\n");
        js.append("    if (AB && AB.prototype && AB.prototype.getChannelData) {\n");
        js.append("      const origCh = AB.prototype.getChannelData;\n");
        js.append("      const wrappedCh = maskNative(({ getChannelData(ch) {\n");
        js.append("        const arr = origCh.apply(this, arguments);\n");
        js.append("        try {\n");
        js.append("          if (arr && arr.length >= 32 && !patchedChannels.has(arr)) {\n");
        js.append("            patchedChannels.add(arr);\n");
        js.append("            const rnd = makePrng('aud:' + arr.length + ':' + ch);\n");
        js.append("            for (let i = 0; i < 12; i++) {\n");
        js.append("              const idx = Math.floor(rnd() * arr.length);\n");
        js.append("              arr[idx] = arr[idx] + ((rnd() - 0.5) * 2e-6);\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } catch (_) {}\n");
        js.append("        return arr;\n");
        js.append("      } }).getChannelData, 'getChannelData');\n");
        js.append("      Object.defineProperty(AB.prototype, 'getChannelData', { value: wrappedCh, writable: true, configurable: true });\n");
        js.append("    }\n");
        js.append("    const AN = globalThis.AnalyserNode;\n");
        js.append("    if (AN && AN.prototype && AN.prototype.getFloatFrequencyData) {\n");
        js.append("      const origFreq = AN.prototype.getFloatFrequencyData;\n");
        js.append("      const wrappedFreq = maskNative(({ getFloatFrequencyData(arr) {\n");
        js.append("        const res = origFreq.apply(this, arguments);\n");
        js.append("        try {\n");
        js.append("          if (arr && arr.length >= 16) {\n");
        js.append("            const rnd = makePrng('anl:' + arr.length);\n");
        js.append("            for (let i = 0; i < 8; i++) {\n");
        js.append("              const idx = Math.floor(rnd() * arr.length);\n");
        js.append("              if (Number.isFinite(arr[idx])) arr[idx] += (rnd() - 0.5) * 1e-4;\n");
        js.append("            }\n");
        js.append("          }\n");
        js.append("        } catch (_) {}\n");
        js.append("        return res;\n");
        js.append("      } }).getFloatFrequencyData, 'getFloatFrequencyData');\n");
        js.append("      Object.defineProperty(AN.prototype, 'getFloatFrequencyData', { value: wrappedFreq, writable: true, configurable: true });\n");
        js.append("    }\n");

        // 4. ClientRects (DOMRect-consistent sub-pixel translation preserving width & height invariants)
        js.append("    const EL = globalThis.Element;\n");
        js.append("    if (EL && EL.prototype && typeof globalThis.DOMRect === 'function') {\n");
        js.append("      const rectRnd = makePrng('rects');\n");
        js.append("      const dx = (rectRnd() < 0.5 ? -1 : 1) * (0.0001 + rectRnd() * 0.00035);\n");
        js.append("      const dy = (rectRnd() < 0.5 ? -1 : 1) * (0.0001 + rectRnd() * 0.00035);\n");
        js.append("      const shiftRect = (r) => (r && (r.width > 0 || r.height > 0)) ? new DOMRect(r.x + dx, r.y + dy, r.width, r.height) : r;\n");
        js.append("      const origBcr = EL.prototype.getBoundingClientRect;\n");
        js.append("      if (origBcr) {\n");
        js.append("        const wrappedBcr = maskNative(({ getBoundingClientRect() {\n");
        js.append("          return shiftRect(origBcr.apply(this, arguments));\n");
        js.append("        } }).getBoundingClientRect, 'getBoundingClientRect');\n");
        js.append("        Object.defineProperty(EL.prototype, 'getBoundingClientRect', { value: wrappedBcr, writable: true, configurable: true });\n");
        js.append("      }\n");
        js.append("      const origRects = EL.prototype.getClientRects;\n");
        js.append("      if (origRects) {\n");
        js.append("        const wrappedRects = maskNative(({ getClientRects() {\n");
        js.append("          const list = origRects.apply(this, arguments);\n");
        js.append("          if (!list || list.length === 0) return list;\n");
        js.append("          const arr = Array.from(list, shiftRect);\n");
        js.append("          arr.item = maskNative(({ item(i) { return arr[i] || null; } }).item, 'item');\n");
        js.append("          try { Object.setPrototypeOf(arr, DOMRectList.prototype); } catch (_) {}\n");
        js.append("          return arr;\n");
        js.append("        } }).getClientRects, 'getClientRects');\n");
        js.append("        Object.defineProperty(EL.prototype, 'getClientRects', { value: wrappedRects, writable: true, configurable: true });\n");
        js.append("      }\n");
        js.append("    }\n");
        js.append("  } catch (_) {}\n");
    }
}
