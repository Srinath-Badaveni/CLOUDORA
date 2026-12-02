export type ThemeMode = 'system' | 'dark' | 'light';

export const cloudoraTokens = {
  dark: {
    bg: '#0C0A14',
    surface: '#14111F',
    surface2: '#1C1830',
    surface3: '#251F3D',
    border: '#2E2750',
    accent: '#7C6CFF',
    accent2: '#22D3EE',
    accentGrad: 'linear-gradient(135deg, #7C6CFF, #22D3EE)',
    text: '#F4F2FF',
    muted: '#9A94B8',
    ok: '#34D399',
    okSoft: 'rgba(52, 211, 153, 0.14)',
    warn: '#FBBF24',
    warnSoft: 'rgba(251, 191, 36, 0.14)',
    danger: '#FB7185',
    dangerSoft: 'rgba(251, 113, 133, 0.14)',
  },
  light: {
    bg: '#F7F6FD',
    surface: '#FFFFFF',
    surface2: '#EEEBFA',
    surface3: '#E4DFF7',
    border: '#DDD8F2',
    accent: '#5B4BEA',
    accent2: '#0891B2',
    accentGrad: 'linear-gradient(135deg, #5B4BEA, #0891B2)',
    text: '#17142B',
    muted: '#5E5980',
    ok: '#059669',
    okSoft: 'rgba(5, 150, 105, 0.12)',
    warn: '#B45309',
    warnSoft: 'rgba(217, 119, 6, 0.14)',
    danger: '#E11D48',
    dangerSoft: 'rgba(225, 29, 72, 0.12)',
  },
  radii: {
    card: 20,
    control: 14,
    pill: 999,
  },
  spacing: {
    xs: 4,
    sm: 8,
    md: 12,
    lg: 16,
    xl: 20,
    xxl: 24,
    xxxl: 32,
  },
  typography: {
    scale: [12, 14, 16, 20, 28] as const,
    weights: {
      regular: 400,
      medium: 500,
      semibold: 600,
    },
  },
  motion: {
    fastMs: 150,
    normalMs: 220,
    easing: 'cubic-bezier(0.22, 1, 0.36, 1)',
  },
} as const;

export function getInitialThemeMode(): ThemeMode {
  try {
    const saved = localStorage.getItem('cloudora_theme');
    if (saved === 'dark' || saved === 'light' || saved === 'system') return saved;
  } catch {
    // ignore storage errors
  }
  return 'system';
}

export function applyThemeMode(mode: ThemeMode): 'dark' | 'light' {
  try {
    localStorage.setItem('cloudora_theme', mode);
  } catch {
    // ignore
  }
  const prefersLight =
    typeof window !== 'undefined' &&
    window.matchMedia &&
    window.matchMedia('(prefers-color-scheme: light)').matches;
  const resolved: 'dark' | 'light' = mode === 'system' ? (prefersLight ? 'light' : 'dark') : mode;
  if (typeof document !== 'undefined') {
    document.documentElement.dataset.theme = resolved;
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) {
      meta.setAttribute('content', resolved === 'light' ? cloudoraTokens.light.bg : cloudoraTokens.dark.bg);
    }
  }
  return resolved;
}
