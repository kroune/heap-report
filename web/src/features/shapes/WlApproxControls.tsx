import { Box, Button, IconButton, Paper, Stack, TextField, Typography } from '@mui/material';
import CloseIcon from '@mui/icons-material/Close';
import type { WlApproxConfig } from '../../data/types';

export const DEFAULT_WL_CONFIG: WlApproxConfig = {
  exactDepth: 1,
  iterations: 2,
  radius: 2,
  threshold: 0.20,
  maxCandidates: 32,
  degreeWindow: 4,
  maxNeighborhoodNodes: 64,
};

const FIELDS: {
  key: keyof WlApproxConfig; label: string; min: number; max: number; step: number;
}[] = [
  { key: 'exactDepth', label: 'Exact depth', min: 0, max: 8, step: 1 },
  { key: 'iterations', label: 'WL iterations', min: 0, max: 8, step: 1 },
  { key: 'radius', label: 'Radius', min: 0, max: 8, step: 1 },
  { key: 'threshold', label: 'Distance threshold', min: 0, max: 1, step: 0.05 },
  { key: 'maxCandidates', label: 'Candidates', min: 1, max: 4096, step: 1 },
  { key: 'degreeWindow', label: 'Degree window', min: 0, max: 1000000, step: 1 },
  { key: 'maxNeighborhoodNodes', label: 'Neighborhood cap', min: 1, max: 4096, step: 1 },
];

export function WlApproxControls({ config, onChange, onRun, busy, onClose }: {
  config: WlApproxConfig;
  onChange: (config: WlApproxConfig) => void;
  onRun: (config: WlApproxConfig) => void;
  busy: boolean;
  onClose: () => void;
}) {
  return <Paper variant="outlined" aria-label="WL approximate collapse settings" sx={{ p: 1.5, mb: 1 }}>
    <Stack spacing={1.25}>
      <Stack direction="row" spacing={1} alignItems="center">
        <Typography variant="subtitle2">WL approximate collapse</Typography>
        <Typography variant="caption" color="text.secondary">
          Approximate identity · exact object, byte, root and edge totals
        </Typography>
        <Box flex={1} />
        <IconButton size="small" aria-label="Close WL approximate controls" onClick={onClose}>
          <CloseIcon fontSize="small" />
        </IconButton>
      </Stack>
      <Stack direction="row" spacing={1} flexWrap="wrap" useFlexGap>
        {FIELDS.map((field) => <TextField
          key={field.key}
          size="small"
          type="number"
          label={field.label}
          value={config[field.key]}
          disabled={busy}
          inputProps={{ min: field.min, max: field.max, step: field.step }}
          sx={{ width: field.key === 'threshold' || field.key === 'maxNeighborhoodNodes' ? 160 : 135 }}
          onChange={(event) => onChange({
            ...config,
            [field.key]: event.target.value === '' ? 0 : Number(event.target.value),
          })}
        />)}
      </Stack>
      <Stack direction="row" spacing={1.5} alignItems="center" flexWrap="wrap">
        <Button size="small" variant="contained" disabled={busy} onClick={() => onRun(config)}>
          Run WL analysis
        </Button>
        <Typography variant="caption" color="text.secondary">
          Background job · computes and publishes only this approximate WL result.
        </Typography>
      </Stack>
    </Stack>
  </Paper>;
}
