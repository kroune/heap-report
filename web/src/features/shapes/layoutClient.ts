import { sugiyamaInput } from '../../../viz/shapes/sugiyama-layout';

export function layoutWithEngine(layout: any, signal?: AbortSignal): Promise<any> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(new DOMException('Sugiyama layout cancelled', 'AbortError'));
      return;
    }
    const worker = new Worker(new URL('./layout.worker.js', import.meta.url), { type: 'module' });
    const cleanup = () => signal?.removeEventListener('abort', cancel);
    const cancel = () => {
      worker.terminate();
      cleanup();
      reject(new DOMException('Sugiyama layout cancelled', 'AbortError'));
    };
    signal?.addEventListener('abort', cancel, { once: true });
    worker.onmessage = (event) => {
      worker.terminate();
      cleanup();
      if (event.data.ok) resolve(event.data.result);
      else reject(new Error(event.data.error || 'Sugiyama layout failed'));
    };
    worker.onerror = (event) => {
      worker.terminate();
      cleanup();
      reject(new Error(event.message || 'Sugiyama worker failed'));
    };
    worker.postMessage({ input: sugiyamaInput(layout) });
  });
}
