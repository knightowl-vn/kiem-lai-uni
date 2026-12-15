/* ============================================================================
 * KIEM LAI UNIVERSE — UIUX-HOME06B.2 COMPACT WEBGL2 INK-BLEED SEAM STRIP
 * ============================================================================
 * Deferred post-paint Desktop atmospheric seam upgrade.
 * - Feathered SVG fallback (#heroSeamSvg) remains instant at t = 0 and on any
 *   WebGL2 unavailability, shader error, or context loss.
 * - Cleans up shaders/program safely on compilation/link error and destroy().
 * ============================================================================ */

(function (root, factory) {
  'use strict';
  if (typeof module === 'object' && typeof module.exports === 'object') {
    module.exports = factory();
  } else {
    root.KiemLaiInkSeam = factory();
  }
})(typeof globalThis !== 'undefined' ? globalThis : typeof window !== 'undefined' ? window : this, function () {
  'use strict';

  const VERT = `#version 300 es
    out vec2 vUv;
    void main() {
      vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
      vUv = vec2(p.x, 1.0 - p.y);
      gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
    }`;

  const FRAG = `#version 300 es
    precision highp float;
    in vec2 vUv;
    out vec4 outColor;
    uniform vec2 uSize;
    uniform float uProgress;
    uniform float uTime;
    uniform vec3 uPaper;
    uniform vec3 uInk;

    float hash(vec2 p) {
      p = fract(p * vec2(123.34, 456.21));
      p += dot(p, p + 45.32);
      return fract(p.x * p.y);
    }
    float noise(vec2 p) {
      vec2 i = floor(p);
      vec2 f = fract(p);
      f = f * f * (3.0 - 2.0 * f);
      return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x),
                 mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
    }
    float fbm(vec2 p) {
      float v = 0.0; float amp = 0.5;
      mat2 rot = mat2(0.80, -0.60, 0.60, 0.80);
      for (int i = 0; i < 4; i++) {
        v += amp * noise(p);
        p = rot * p * 2.05 + vec2(1.7, 9.2);
        amp *= 0.5;
      }
      return v;
    }
    void main() {
      vec2 px = vUv * uSize;
      float yNorm = vUv.y;
      vec2 q = vec2(px.x / 280.0, (px.y + uProgress * 65.0) / 170.0);
      vec2 w = vec2(fbm(q + vec2(uTime * 0.04, 0.0)), fbm(q + vec2(5.2, 1.3)));
      float lobes = fbm(q * 1.15 + 1.85 * w);
      float fray  = fbm(px / 22.0 + 2.4 * w);
      float fiber = pow(fbm(vec2(px.x / 32.0, px.y / 110.0)), 2.6);
      float organic = (lobes - 0.48) * 0.55 + (fray - 0.5) * 0.14 + fiber * 0.22;
      float baseline = mix(0.62, 0.36, clamp(uProgress, 0.0, 1.0));
      float edge = baseline + organic;
      float feather = 0.045 + 0.035 * clamp(uProgress, 0.0, 1.0);
      float paperMask = smoothstep(edge - feather, edge + feather, yNorm);
      float rim = smoothstep(edge - feather * 2.4, edge, yNorm) * (1.0 - paperMask);
      vec3 col = mix(uInk, uPaper, paperMask);
      float alpha = clamp(paperMask + rim * 0.52, 0.0, 1.0);
      outColor = vec4(col * alpha, alpha);
    }`;

  function parseCssColor(varName, win, doc) {
    const w = win || (typeof window !== 'undefined' ? window : null);
    const d = doc || (typeof document !== 'undefined' ? document : null);
    if (!w || !d || !d.documentElement || typeof w.getComputedStyle !== 'function') {
      return [0.957, 0.945, 0.925];
    }
    const raw = w.getComputedStyle(d.documentElement).getPropertyValue(varName).trim();
    if (raw.startsWith('#') && raw.length >= 7) {
      return [
        parseInt(raw.slice(1, 3), 16) / 255,
        parseInt(raw.slice(3, 5), 16) / 255,
        parseInt(raw.slice(5, 7), 16) / 255
      ];
    }
    const rgb = raw.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/i);
    if (rgb) {
      return [Number(rgb[1]) / 255, Number(rgb[2]) / 255, Number(rgb[3]) / 255];
    }
    return [0.957, 0.945, 0.925];
  }

  function createUnsupportedHandle() {
    return {
      supported: false,
      isLost: function () { return true; },
      render: function () {},
      resize: function () {},
      simulateContextLoss: function () { return false; },
      destroy: function () {}
    };
  }

  function createInkSeamStrip(canvas, options) {
    const opts = Object.assign({
      paperVar: '--kl-home-novel-bg',
      inkColor: [0.055, 0.085, 0.105],
      getProgress: null,
      onContextLost: function () {},
      win: typeof window !== 'undefined' ? window : null,
      doc: typeof document !== 'undefined' ? document : null
    }, options || {});

    if (!canvas || typeof canvas.getContext !== 'function') {
      return createUnsupportedHandle();
    }

    let gl = null;
    try {
      gl = canvas.getContext('webgl2', { premultipliedAlpha: true, alpha: true, antialias: false });
    } catch (_err) {
      return createUnsupportedHandle();
    }
    if (!gl) {
      return createUnsupportedHandle();
    }

    let lost = false;
    let vs = null;
    let fs = null;
    let prog = null;

    function compile(type, src) {
      const s = gl.createShader(type);
      if (!s) throw new Error('WebGL2 createShader returned null');
      gl.shaderSource(s, src);
      gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) {
        const log = typeof gl.getShaderInfoLog === 'function' ? gl.getShaderInfoLog(s) : 'Shader compile failed';
        if (typeof gl.deleteShader === 'function') gl.deleteShader(s);
        throw new Error(log || 'Shader compile failed');
      }
      return s;
    }

    try {
      vs = compile(gl.VERTEX_SHADER, VERT);
      fs = compile(gl.FRAGMENT_SHADER, FRAG);
      prog = gl.createProgram();
      if (!prog) throw new Error('WebGL2 createProgram returned null');
      gl.attachShader(prog, vs);
      gl.attachShader(prog, fs);
      gl.linkProgram(prog);
      if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
        const log = typeof gl.getProgramInfoLog === 'function' ? gl.getProgramInfoLog(prog) : 'Program link failed';
        throw new Error(log || 'Program link failed');
      }
    } catch (_err) {
      try {
        if (prog && typeof gl.deleteProgram === 'function') gl.deleteProgram(prog);
        if (vs && typeof gl.deleteShader === 'function') gl.deleteShader(vs);
        if (fs && typeof gl.deleteShader === 'function') gl.deleteShader(fs);
      } catch (_cleanupErr) {}
      return createUnsupportedHandle();
    }

    const loc = {
      uSize: gl.getUniformLocation(prog, 'uSize'),
      uProgress: gl.getUniformLocation(prog, 'uProgress'),
      uTime: gl.getUniformLocation(prog, 'uTime'),
      uPaper: gl.getUniformLocation(prog, 'uPaper'),
      uInk: gl.getUniformLocation(prog, 'uInk')
    };

    let width = 1;
    let height = 1;

    function resize() {
      if (lost || (typeof gl.isContextLost === 'function' && gl.isContextLost())) return;
      const rect = typeof canvas.getBoundingClientRect === 'function'
        ? canvas.getBoundingClientRect()
        : { width: 1280, height: 148 };
      const dpr = Math.min(1.5, (opts.win && opts.win.devicePixelRatio) || 1);
      width = Math.max(1, Math.round(rect.width || 1));
      height = Math.max(1, Math.round(rect.height || 1));
      canvas.width = Math.round(width * dpr);
      canvas.height = Math.round(height * dpr);
    }

    function render(progress, timeSec) {
      if (lost || (typeof gl.isContextLost === 'function' && gl.isContextLost())) return;
      gl.viewport(0, 0, canvas.width, canvas.height);
      gl.useProgram(prog);
      gl.uniform2f(loc.uSize, width, height);
      gl.uniform1f(loc.uProgress, progress);
      gl.uniform1f(loc.uTime, timeSec || 0);
      const paper = parseCssColor(opts.paperVar, opts.win, opts.doc);
      gl.uniform3f(loc.uPaper, paper[0], paper[1], paper[2]);
      gl.uniform3f(loc.uInk, opts.inkColor[0], opts.inkColor[1], opts.inkColor[2]);
      gl.clearColor(0, 0, 0, 0);
      gl.clear(gl.COLOR_BUFFER_BIT);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
    }

    const onContextLost = function (e) {
      if (e && typeof e.preventDefault === 'function') e.preventDefault();
      lost = true;
      opts.onContextLost();
    };
    if (typeof canvas.addEventListener === 'function') {
      canvas.addEventListener('webglcontextlost', onContextLost, false);
    }

    resize();
    render(opts.getProgress ? opts.getProgress() : 0.35, 0);

    const onResize = function () {
      resize();
      render(opts.getProgress ? opts.getProgress() : 0.35, 0);
    };
    if (opts.win && typeof opts.win.addEventListener === 'function') {
      opts.win.addEventListener('resize', onResize, { passive: true });
    }

    return {
      supported: true,
      isLost: function () { return lost || (typeof gl.isContextLost === 'function' && gl.isContextLost()); },
      resize,
      render,
      simulateContextLoss: function () {
        const ext = typeof gl.getExtension === 'function' ? gl.getExtension('WEBGL_lose_context') : null;
        if (ext && typeof ext.loseContext === 'function') {
          ext.loseContext();
          return true;
        }
        lost = true;
        opts.onContextLost();
        return true;
      },
      destroy: function () {
        if (opts.win && typeof opts.win.removeEventListener === 'function') {
          opts.win.removeEventListener('resize', onResize);
        }
        if (typeof canvas.removeEventListener === 'function') {
          canvas.removeEventListener('webglcontextlost', onContextLost);
        }
        if (!lost && !(typeof gl.isContextLost === 'function' && gl.isContextLost())) {
          try {
            if (typeof gl.deleteProgram === 'function') gl.deleteProgram(prog);
            if (vs && typeof gl.deleteShader === 'function') gl.deleteShader(vs);
            if (fs && typeof gl.deleteShader === 'function') gl.deleteShader(fs);
          } catch (_err) {}
        }
      }
    };
  }

  return {
    createInkSeamStrip,
    parseCssColor
  };
});
