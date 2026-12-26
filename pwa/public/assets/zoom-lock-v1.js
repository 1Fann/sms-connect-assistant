(() => {
  'use strict';
  function preventZoom(event) {
    if (event.cancelable) event.preventDefault();
  }
  // Safari can ignore viewport zoom limits. WebKit gesture events cover its native pinch.
  for (const type of ['gesturestart', 'gesturechange']) {
    document.addEventListener(type, preventZoom, { capture: true, passive: false });
  }
  function preventPinch(event) {
    if (event.touches.length > 1) preventZoom(event);
  }
  document.addEventListener('touchstart', preventPinch, { capture: true, passive: false });
  document.addEventListener('touchmove', preventPinch, { capture: true, passive: false });
})();

