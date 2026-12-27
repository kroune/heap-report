import { computeSugiyamaLayout } from '../../../viz/shapes/sugiyama-engine.js';

self.onmessage = async (event) => {
  try {
    const result = await computeSugiyamaLayout(event.data.input);
    self.postMessage({ ok: true, result });
  } catch (error) {
    self.postMessage({ ok: false,
      error: error instanceof Error ? error.stack || error.message : String(error) });
  }
};
