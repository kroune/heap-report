import { afterEach, describe, expect, it, vi } from 'vitest';
import { layoutWithEngine } from './layoutClient';

class FakeWorker {
  static instances: FakeWorker[] = [];
  onmessage: ((event: MessageEvent) => void) | null = null;
  onerror: ((event: ErrorEvent) => void) | null = null;
  terminated = false;

  constructor() {
    FakeWorker.instances.push(this);
  }

  postMessage() {}

  terminate() {
    this.terminated = true;
  }
}

afterEach(() => vi.unstubAllGlobals());

describe('layoutWithEngine', () => {
  it('terminates an abandoned worker when the query is cancelled', async () => {
    vi.stubGlobal('Worker', FakeWorker);
    const controller = new AbortController();
    const pending = layoutWithEngine({ nodes: [], edges: [] }, controller.signal);

    controller.abort();

    await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
    expect(FakeWorker.instances.at(-1)?.terminated).toBe(true);
  });
});
