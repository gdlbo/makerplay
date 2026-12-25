(() => {
  const config = globalThis.__makerplayRuntimeConfig || {};
  const patchCanvasReadback = prototype => {
    const nativeGetContext = prototype?.getContext;
    if (typeof nativeGetContext !== "function" || nativeGetContext.__makerplayWillReadFrequently)
      return;
    const getContext = function (type, attributes) {
      if (type === "webgl" || type === "webgl2" || type === "experimental-webgl") {
        // Returning null makes MV/Pixi fall back to the canvas renderer.
        if (config.webGlEnabled === false) return null;
        if (config.forceWebGl2 && type !== "webgl2") {
          return nativeGetContext.call(this, "webgl2", attributes) ||
            nativeGetContext.apply(this, arguments);
        }
        return nativeGetContext.apply(this, arguments);
      }
      if (type !== "2d") return nativeGetContext.apply(this, arguments);
      // willReadFrequently forces a CPU canvas: worth it for small readback
      // bitmaps, harmful for the fullscreen game canvas renderer, so by
      // default only canvases up to 512x512 get it. The per-game setting
      // forces it on every 2D canvas regardless of size.
      const area = (this.width || 0) * (this.height || 0);
      if (!config.forceWillReadFrequently && area > 512 * 512)
        return nativeGetContext.apply(this, arguments);
      return nativeGetContext.call(this, type, {
        ...(attributes || {}),
        willReadFrequently: true,
      });
    };
    getContext.__makerplayWillReadFrequently = true;
    prototype.getContext = getContext;
  };
  patchCanvasReadback(globalThis.HTMLCanvasElement?.prototype);
  patchCanvasReadback(globalThis.OffscreenCanvas?.prototype);

  const content =
    "width=device-width,initial-scale=1,minimum-scale=1,maximum-scale=1,user-scalable=no";
  const gameElements =
    "#GameCanvas, #UpperCanvas, #GameVideo, #gameCanvas, #upperCanvas, #gameVideo";
  const installCanvasCoordinateMapping = () => {
    const graphics = globalThis.Graphics;
    if (
      !graphics ||
      graphics.__makerplayCanvasCoordinateMapping ||
      typeof graphics.pageToCanvasX !== "function" ||
      typeof graphics.pageToCanvasY !== "function"
    )
      return false;
    // Touch move events call this per axis; the rect only changes when the
    // canvas or viewport geometry does, so cache it against that geometry
    // instead of forcing a layout read on every event.
    let cachedRect = null;
    let cachedRectKey = "";
    const canvasRect = canvas => {
      const key = [
        canvas.width,
        canvas.height,
        canvas.style && canvas.style.width,
        canvas.style && canvas.style.height,
        window.innerWidth,
        window.innerHeight,
      ].join("|");
      if (!cachedRect || key !== cachedRectKey) {
        cachedRect = canvas.getBoundingClientRect();
        cachedRectKey = key;
      }
      return cachedRect;
    };
    const pageToCanvas = (pageCoordinate, axis) => {
      const canvas = graphics._canvas;
      if (!canvas) return 0;
      // getBoundingClientRect is viewport-relative; page coords include scroll.
      const rect = canvasRect(canvas);
      const displayedSize = axis === "x" ? rect.width : rect.height;
      const canvasSize = axis === "x" ? canvas.width : canvas.height;
      const clientCoordinate = pageCoordinate - (axis === "x" ? window.scrollX : window.scrollY);
      const displayedOffset = axis === "x" ? rect.left : rect.top;
      if (!displayedSize || !canvasSize) return 0;
      return Math.round(((clientCoordinate - displayedOffset) * canvasSize) / displayedSize);
    };
    graphics.pageToCanvasX = x => pageToCanvas(x, "x");
    graphics.pageToCanvasY = y => pageToCanvas(y, "y");
    graphics.__makerplayCanvasCoordinateMapping = true;
    return true;
  };
  // Writing a style property the element already has still invalidates
  // style/layout in Chromium, so every write below goes through a
  // compare first; a coalesced re-apply over an unchanged page is free.
  const setStyle = (element, property, value) => {
    if (
      element.style.getPropertyValue(property) !== value ||
      element.style.getPropertyPriority(property) !== "important"
    ) {
      element.style.setProperty(property, value, "important");
    }
  };
  const setPlainStyle = (element, property, value) => {
    if (element.style[property] !== value) element.style[property] = value;
  };
  const fitGameElements = () => {
    const viewportWidth = document.documentElement?.clientWidth || window.innerWidth;
    const viewportHeight = document.documentElement?.clientHeight || window.innerHeight;
    document.querySelectorAll(gameElements).forEach(element => {
      const sourceWidth = Number(element.width) || Number(element.getAttribute("width"));
      const sourceHeight = Number(element.height) || Number(element.getAttribute("height"));
      if (!sourceWidth || !sourceHeight || !viewportWidth || !viewportHeight) return;
      const fitScale = Math.min(viewportWidth / sourceWidth, viewportHeight / sourceHeight);
      const integerScale = Math.floor(fitScale);
      const scale = config.scaleMode === "INTEGER" && integerScale >= 1 ? integerScale : fitScale;
      setStyle(element, "position", "fixed");
      setStyle(element, "left", "50%");
      setStyle(element, "top", "50%");
      setStyle(element, "right", "auto");
      setStyle(element, "bottom", "auto");
      setStyle(element, "margin", "0px");
      setStyle(element, "transform", "translate(-50%, -50%)");
      const width = config.scaleMode === "STRETCH" ? viewportWidth : sourceWidth * scale;
      const height = config.scaleMode === "STRETCH" ? viewportHeight : sourceHeight * scale;
      setStyle(element, "width", `${width}px`);
      setStyle(element, "height", `${height}px`);
      setStyle(
        element,
        "image-rendering",
        config.pixelSmoothing === false ? "pixelated" : "auto",
      );
    });
  };
  const applyViewport = () => {
    installCanvasCoordinateMapping();
    let viewport = document.querySelector('meta[name="viewport"]');
    if (!viewport && document.head) {
      viewport = document.createElement("meta");
      viewport.name = "viewport";
      document.head.appendChild(viewport);
    }
    if (viewport && viewport.content !== content) viewport.content = content;
    const root = document.documentElement;
    if (root) {
      setPlainStyle(root, "width", "100%");
      setPlainStyle(root, "height", "100%");
      setPlainStyle(root, "margin", "0px");
      setPlainStyle(root, "overflow", "hidden");
    }
    if (document.body) {
      setPlainStyle(document.body, "width", "100%");
      setPlainStyle(document.body, "height", "100%");
      setPlainStyle(document.body, "margin", "0px");
      setPlainStyle(document.body, "overflow", "hidden");
    }
    fitGameElements();
  };
  // Mutation bursts (plugin DOM churn, picture elements) coalesce into a
  // single apply on the next frame instead of one full pass per record.
  let applyScheduled = false;
  const scheduleApply = () => {
    if (applyScheduled) return;
    applyScheduled = true;
    requestAnimationFrame(() => {
      applyScheduled = false;
      applyViewport();
    });
  };
  // Only mutations that can change the fit matter: a game element (or a
  // subtree containing one) appearing/leaving, the viewport meta or body
  // arriving, or a game element's width/height attributes changing. Our
  // own style writes are not observed at all (no "style" in the filter).
  const nodeAffectsLayout = node => {
    if (!node || node.nodeType !== 1) return false;
    if (node.matches(gameElements)) return true;
    if (node.tagName === "BODY" || node.tagName === "HEAD") return true;
    if (node.tagName === "META" && node.getAttribute("name") === "viewport") return true;
    return node.querySelector(gameElements) !== null;
  };
  const mutationAffectsLayout = mutation => {
    if (mutation.type === "attributes") {
      return mutation.target.matches(gameElements);
    }
    for (const node of mutation.addedNodes) if (nodeAffectsLayout(node)) return true;
    for (const node of mutation.removedNodes) if (nodeAffectsLayout(node)) return true;
    return false;
  };
  applyViewport();
  if (!globalThis.__makerplayViewportObserver) {
    const observer = new MutationObserver(mutations => {
      if (mutations.some(mutationAffectsLayout)) scheduleApply();
    });
    observer.observe(document, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["width", "height"],
    });
    globalThis.__makerplayViewportObserver = observer;
    window.addEventListener(
      "DOMContentLoaded",
      () => {
        applyViewport();
        requestAnimationFrame(() => {
          window.dispatchEvent(new Event("resize"));
          fitGameElements();
        });
      },
      { once: true },
    );
    window.addEventListener("resize", scheduleApply, { passive: true });
  } else {
    requestAnimationFrame(() => {
      window.dispatchEvent(new Event("resize"));
      fitGameElements();
    });
  }
})();
