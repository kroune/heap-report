import { useState } from 'react';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { WlApproxConfig } from '../../data/types';
import { DEFAULT_WL_CONFIG, WlApproxControls } from './WlApproxControls';

afterEach(cleanup);

function Harness({ onRun, busy = false }: { onRun: (config: WlApproxConfig) => void; busy?: boolean }) {
  const [config, setConfig] = useState(DEFAULT_WL_CONFIG);
  return <WlApproxControls config={config} onChange={setConfig} onRun={onRun}
    busy={busy} onClose={() => undefined} />;
}

describe('WlApproxControls', () => {
  it('edits every WL parameter and submits the complete configuration', () => {
    const onRun = vi.fn();
    render(<Harness onRun={onRun} />);

    const changes: [string, string][] = [
      ['Exact depth', '2'], ['WL iterations', '3'], ['Radius', '4'],
      ['Distance threshold', '0.35'], ['Candidates', '64'],
      ['Degree window', '8'], ['Neighborhood cap', '128'],
    ];
    for (const [label, value] of changes) fireEvent.change(screen.getByLabelText(label), { target: { value } });
    fireEvent.click(screen.getByRole('button', { name: 'Run WL analysis' }));

    expect(onRun).toHaveBeenCalledWith({
      exactDepth: 2, iterations: 3, radius: 4, threshold: 0.35,
      maxCandidates: 64, degreeWindow: 8, maxNeighborhoodNodes: 128,
    });
  });

  it('disables edits and submission while a shapes job is active', () => {
    render(<Harness onRun={vi.fn()} busy />);
    expect(screen.getByRole('button', { name: 'Run WL analysis' })).toBeDisabled();
    expect(screen.getByLabelText('Distance threshold')).toBeDisabled();
    expect(screen.getByLabelText('Neighborhood cap')).toBeDisabled();
  });
});
