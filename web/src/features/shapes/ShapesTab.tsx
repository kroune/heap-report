import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Box, Button, Card, MenuItem, Select, Stack, ToggleButton, ToggleButtonGroup, Typography } from '@mui/material';
import AccountTreeIcon from '@mui/icons-material/AccountTree';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { EmptyState, ErrorState, LoadingState } from '../../components/QueryState';
import { ApiError, errorMessage, unwrap } from '../../data/http';
import { queryKeys, useJobs } from '../../data/queries';
import { useRepository } from '../../data/RepositoryContext';
import type { DumpInfo, LocalShapesMode, ShapesVariant, WlApproxConfig } from '../../data/types';
import { shapesViewModel } from '../../viz/prepare';
import { applySugiyamaLayout } from '../../../viz/shapes/sugiyama-layout';
import { layoutWithEngine } from './layoutClient';
import { ShapesCanvas } from './ShapesCanvas';
import { DEFAULT_WL_CONFIG, WlApproxControls } from './WlApproxControls';

const VIEW_STORAGE_KEY = 'heap-report.shapes.view.v1';
const RUN_CLASS = 'run:class';
const RUN_WL_EXACT = 'run:wl-exact';
const RUN_WL_APPROXIMATE = 'run:wl-approximate';
type LayoutMode = 'dag' | 'sugiyama';
type ViewSettings = { metric: 'shallow' | 'count'; variant: string; layoutMode: LayoutMode;
  granularity: 'auto' | 'roles' | 'packages2' };
const DEFAULT_VIEW: ViewSettings = { metric: 'shallow', variant: 'exact', layoutMode: 'dag', granularity: 'auto' };

const payloadRevisions = new WeakMap<object, number>();
let nextPayloadRevision = 1;
function payloadRevision(payload: unknown): number {
  if (!payload || typeof payload !== 'object') return 0;
  let revision = payloadRevisions.get(payload);
  if (!revision) {
    revision = nextPayloadRevision++;
    payloadRevisions.set(payload, revision);
  }
  return revision;
}

function VariantMenuLabel({ item }: { item: ShapesVariant }) {
  if (item.wl) {
    const wl = item.wl;
    return <Box>
      <Typography variant="body2">WL approximate · threshold {wl.threshold} · {item.shapes.toLocaleString()} groups</Typography>
      <Typography variant="caption" color="text.secondary">
        exact ↓{wl.exactDepth} · WL {wl.iterations} · radius {wl.radius} · candidates {wl.maxCandidates} · degree ±{wl.degreeWindow} · neighborhood {wl.maxNeighborhoodNodes}
      </Typography>
    </Box>;
  }
  if (item.wlBaseline) {
    return <Box>
      <Typography variant="body2">WL exact · Multiset ↓{item.down} · {item.shapes.toLocaleString()} groups</Typography>
      <Typography variant="caption" color="text.secondary">Exact bounded structural identity</Typography>
    </Box>;
  }
  return <>Class · {item.shapes.toLocaleString()} groups</>;
}

function localResultVariant(detail: string | undefined): string | null {
  return /^(?:Class|WL exact|WL approximate) ([a-z0-9-]+)$/.exec(detail || '')?.[1] || null;
}

function jobModeLabel(detail: string | undefined): string {
  if (detail?.startsWith('Class')) return 'Class';
  if (detail?.startsWith('WL exact')) return 'WL exact';
  if (detail?.startsWith('WL approximate')) return 'WL approximate';
  return 'Exact';
}

function loadViewSettings(): ViewSettings {
  try {
    const saved = JSON.parse(localStorage.getItem(VIEW_STORAGE_KEY) || 'null');
    if (!saved || typeof saved !== 'object') return DEFAULT_VIEW;
    return {
      metric: saved.metric === 'count' ? 'count' : 'shallow',
      variant: typeof saved.variant === 'string' ? saved.variant : 'exact',
      layoutMode: saved.layoutMode === 'sugiyama' ? 'sugiyama' : 'dag',
      granularity: saved.granularity === 'packages2' ? 'packages2' : saved.granularity === 'roles' ? 'roles' : 'auto',
    };
  } catch { return DEFAULT_VIEW; }
}

export function ShapesTab({ dump, inline }: { dump: DumpInfo | null; inline: boolean }) {
  const repository = useRepository();
  const queryClient = useQueryClient();
  const [view, setView] = useState<ViewSettings>(loadViewSettings);
  const { metric, variant, layoutMode, granularity } = view;
  const updateView = (patch: Partial<ViewSettings>) => setView(current => ({ ...current, ...patch }));
  const setVariant = (variant: string) => updateView({ variant });
  const [pendingJob, setPendingJob] = useState<number | null>(null);
  const [status, setStatus] = useState('');
  const [starting, setStarting] = useState(false);
  const [wlOpen, setWlOpen] = useState(false);
  const [wlConfig, setWlConfig] = useState<WlApproxConfig>(DEFAULT_WL_CONFIG);
  const previousDump = useRef(dump?.id);
  const blocked = !inline && (!dump || dump.state === 'remote' || dump.state === 'failed');
  const jobsQuery = useJobs(!inline);
  const query = useQuery({
    queryKey: queryKeys.shapes(dump?.id || '', variant),
    queryFn: async () => {
      try { return unwrap(await repository.shapes(dump!.id, variant)); }
      catch (error) { if (error instanceof ApiError && error.status === 404) return null; throw error; }
    },
    enabled: !blocked && Boolean(dump), retry: false,
  });

  const activeShapesJobId = jobsQuery.data?.find((job) => job.kind === 'shapes' && job.dump === dump?.id &&
    (job.state === 'queued' || job.state === 'running'))?.id ?? null;
  const effectivePendingJob = pendingJob ?? activeShapesJobId;
  const analysisBusy = starting || effectivePendingJob != null || jobsQuery.isLoading;

  useEffect(() => {
    try { localStorage.setItem(VIEW_STORAGE_KEY, JSON.stringify(view)); } catch { /* storage may be disabled */ }
  }, [view]);
  useEffect(() => {
    const changed = previousDump.current !== dump?.id;
    previousDump.current = dump?.id;
    setPendingJob(null); setStatus('');
    if (changed) setWlOpen(false);
  }, [dump?.id]);
  useEffect(() => {
    if (effectivePendingJob == null) return;
    const job = jobsQuery.data?.find((item) => item.id === effectivePendingJob);
    if (!job) return;
    const modeLabel = jobModeLabel(job.detail);
    if (job.state === 'done') {
      const resultVariant = localResultVariant(job.detail);
      setPendingJob(null);
      setWlOpen(false);
      if (resultVariant) setVariant(resultVariant);
      else if (modeLabel === 'Exact') setVariant('exact');
      setStatus(`${modeLabel} analysis finished.`);
      queryClient.invalidateQueries({ queryKey: ['shapes', dump!.id] });
    } else if (job.state === 'failed' || job.state === 'cancelled') {
      setPendingJob(null);
      setStatus(`${modeLabel} analysis ${job.state}: ${job.error || 'see jobs panel'}`);
    } else {
      const phase = job.log?.filter((line) => line.trim()).at(-1);
      setStatus(`${modeLabel} analysis ${job.state}…${phase ? ` ${phase}` : ''}`);
    }
  }, [jobsQuery.data, effectivePendingJob, dump, queryClient]);

  const analyze = async () => {
    if (!dump || inline) return;
    setStarting(true); setStatus('Queueing exact heap-wide analysis…');
    try {
      const result = await repository.shapesAnalyze(dump.id);
      if (!result.ok) { setStatus(`Analysis failed: ${result.error}`); return; }
      if (result.data.state === 'done') {
        setStatus('Exact analysis finished.'); setVariant('exact');
        queryClient.invalidateQueries({ queryKey: ['shapes', dump.id] });
      } else if (result.data.state === 'failed' || result.data.state === 'cancelled') {
        setStatus(`Analysis ${result.data.state}: ${result.data.error || ''}`);
      } else setPendingJob(result.data.id);
    } catch (error) { setStatus(`Analysis failed: ${errorMessage(error)}`); }
    finally { setStarting(false); }
  };

  const analyzeLocal = async (mode: LocalShapesMode, config: WlApproxConfig = wlConfig) => {
    if (!dump || inline) return;
    const label = mode === 'class' ? 'Class' : mode === 'wl-exact' ? 'WL exact' : 'WL approximate';
    setStarting(true); setStatus(`Queueing ${label} analysis…`);
    try {
      const result = await repository.shapesAnalyze(dump.id, {
        mode, ...(mode === 'class' ? {} : { wl: config }),
      });
      if (!result.ok) { setStatus(`${label} analysis failed: ${result.error}`); return; }
      const resultVariant = localResultVariant(result.data.detail);
      if (result.data.state === 'done') {
        if (resultVariant) setVariant(resultVariant);
        setWlOpen(false); setStatus(`${label} analysis finished.`);
        queryClient.invalidateQueries({ queryKey: ['shapes', dump.id] });
      } else if (result.data.state === 'failed' || result.data.state === 'cancelled') {
        setStatus(`${label} analysis ${result.data.state}: ${result.data.error || ''}`);
      } else setPendingJob(result.data.id);
    } catch (error) { setStatus(`${label} analysis failed: ${errorMessage(error)}`); }
    finally { setStarting(false); }
  };

  const variants = (query.data?.variants || []).filter(item =>
    item.id === 'class' || item.wlBaseline || item.wl);
  const selectedVariant = variants.find((item) => item.id === variant);
  useEffect(() => {
    if (variant === 'exact') return;
    if (query.data === null || (query.data && !variants.some(item => item.id === variant))) setVariant('exact');
  }, [query.data, variant, variants]);
  const effectiveGranularity = granularity === 'auto'
    ? (query.data?.shapes.length || 0) > 500 ? 'packages2' : 'roles' : granularity;
  const baseVm = useMemo(() => dump ? shapesViewModel(query.data, dump.id, {
    metric, layoutMode: 'dag', granularity: effectiveGranularity,
  }) : null, [dump, query.data, metric, effectiveGranularity]);
  const workerBase = baseVm && 'layout' in baseVm ? baseVm.layout : null;
  const workerLayout = layoutMode === 'sugiyama';
  const layoutQuery = useQuery({
    queryKey: ['shapes-worker-layout', dump?.id, variant, metric, granularity, layoutMode, payloadRevision(query.data)],
    queryFn: ({ signal }) => layoutWithEngine(workerBase, signal),
    enabled: workerLayout && workerBase !== null,
    retry: false, staleTime: Infinity,
  });
  const vm = useMemo(() => {
    if (!workerLayout || !workerBase || !layoutQuery.data) return baseVm;
    return { ...baseVm, layoutMode, layout: applySugiyamaLayout(workerBase, layoutQuery.data) };
  }, [baseVm, workerLayout, workerBase, layoutMode, layoutQuery.data]);
  if (!dump) return <EmptyState>Select a heap dump to explore exact structural shapes.</EmptyState>;
  if (blocked) return <EmptyState>Dump “{dump.id}” is {dump.state}.{dump.error ? ` ${dump.error}` : ''}</EmptyState>;

  const selectCollapse = (value: string) => {
    if (value === RUN_WL_APPROXIMATE) { setWlOpen(true); return; }
    setWlOpen(false);
    if (value === RUN_CLASS) { void analyzeLocal('class'); return; }
    if (value === RUN_WL_EXACT) { void analyzeLocal('wl-exact'); return; }
    setVariant(value);
  };
  const runDisabled = analysisBusy || dump.state !== 'ready';
  const controls = <Stack direction="row" spacing={1.5} alignItems="center" flexWrap="wrap" mb={1}>
    <Typography variant="caption" color="text.secondary">Node size</Typography>
    <ToggleButtonGroup exclusive size="small" value={metric}
      onChange={(_event, value) => value && updateView({ metric: value })}>
      <ToggleButton value="shallow">Shallow</ToggleButton><ToggleButton value="count">Objects</ToggleButton>
    </ToggleButtonGroup>
    {(!inline || variants.length > 0) && <>
      <Typography variant="caption" color="text.secondary">Collapse</Typography>
      <Select size="small" value={wlOpen ? RUN_WL_APPROXIMATE : variant}
        onChange={(event) => selectCollapse(event.target.value)}
        inputProps={{ 'aria-label': 'Collapse variant' }} sx={{ minWidth: 300, maxWidth: 480 }}>
        <MenuItem value="exact">Exact recursive baseline</MenuItem>
        {variants.map((item) => <MenuItem key={item.id} value={item.id}>
          <VariantMenuLabel item={item} />
        </MenuItem>)}
        {!inline && <MenuItem value={RUN_CLASS} disabled={runDisabled}>Class — run analysis</MenuItem>}
        {!inline && <MenuItem value={RUN_WL_EXACT} disabled={runDisabled}>
          WL exact · depth {wlConfig.exactDepth} — run analysis
        </MenuItem>}
        {!inline && <MenuItem value={RUN_WL_APPROXIMATE} disabled={runDisabled && !wlOpen}>
          WL approximate…
        </MenuItem>}
      </Select>
    </>}
    <Typography variant="caption" color="text.secondary">Graph</Typography>
    <Select size="small" value={granularity} onChange={(event) => updateView({
      granularity: event.target.value === 'packages2' ? 'packages2' : 'roles' })}
      inputProps={{ 'aria-label': 'Graph granularity' }}>
      <MenuItem value="auto">Auto (packages for large graphs)</MenuItem>
      <MenuItem value="roles">Class roles</MenuItem>
      <MenuItem value="packages2">Packages (2 segments)</MenuItem>
    </Select>
    <Typography variant="caption" color="text.secondary">Layout</Typography>
    <ToggleButtonGroup exclusive size="small" value={layoutMode}
      onChange={(_event, value) => value && updateView({ layoutMode: value })}>
      <ToggleButton value="dag">DAG</ToggleButton><ToggleButton value="sugiyama">Sugiyama</ToggleButton>
    </ToggleButtonGroup>
    {!inline && <Button size="small" variant="outlined" onClick={analyze} disabled={runDisabled}>
      Analyze exact recursive
    </Button>}
    {query.data && <Typography variant="caption" color="text.secondary">
      {query.data.shapes.length.toLocaleString()} roles · {selectedVariant?.wl
        ? 'WL approximate identity · exact totals' : selectedVariant?.wlBaseline
          ? 'WL exact identity · exact totals' : variant === 'exact'
            ? 'exact recursive identity' : 'class identity · exact totals'}
    </Typography>}
  </Stack>;

  return <Card variant="outlined" className="tool-panel shapes-view"
    sx={{ height: '100%', minHeight: 500, display: 'flex', flexDirection: 'column' }}>
    {controls}
    {wlOpen && !inline && <WlApproxControls config={wlConfig} onChange={setWlConfig}
      onRun={(config) => analyzeLocal('wl-approximate', config)} busy={analysisBusy} onClose={() => setWlOpen(false)} />}
    {status && <Alert severity={status.includes('failed') ? 'error' : 'info'} sx={{ mb: 1 }}>{status}</Alert>}
    {workerLayout && layoutQuery.isLoading &&
      <Alert severity="info" sx={{ mb: 1 }}>Sugiyama is laying out the full DAG in a Web Worker…</Alert>}
    {workerLayout && layoutQuery.isError &&
      <Alert severity="error" sx={{ mb: 1 }}>Sugiyama failed: {errorMessage(layoutQuery.error)}</Alert>}
    {workerLayout && !!layoutQuery.data?.fallbackComponentCount &&
      <Alert severity="info" sx={{ mb: 1 }}>
        DAG placement was used for {layoutQuery.data.fallbackComponentCount.toLocaleString()} large
        {layoutQuery.data.fallbackComponentCount === 1 ? ' component' : ' components'} because ELK was too expensive.
      </Alert>}
    {vm && 'layout' in vm && vm.layout.overlapCount > 0 &&
      <Alert severity="error" sx={{ mb: 1 }}>{vm.layoutMode} left {vm.layout.overlapCount.toLocaleString()} overlapping node pairs.</Alert>}
    {query.isLoading ? <LoadingState>Loading heap-wide shapes…</LoadingState>
      : query.isError ? <ErrorState error={query.error} title="Unable to load shapes" />
        : !query.data?.shapes.length ? <Box className="empty-workspace">
          <AccountTreeIcon />
          <Typography variant="h6">Selected collapse is not analyzed</Typography>
          <Typography color="text.secondary">
            {inline ? 'This snapshot does not contain the selected shapes artifact.'
              : 'Choose another available result above, or run one collapse mode. No sampling.'}
          </Typography>
          {!inline && <Button variant="outlined" onClick={analyze}
            disabled={runDisabled}>Analyze exact recursive</Button>}
        </Box> : <ShapesCanvas vm={vm} />}
  </Card>;
}
