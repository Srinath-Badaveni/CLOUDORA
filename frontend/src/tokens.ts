export type ThemeMode = 'system' | 'dark' | 'light';

export const cloudoraTokens = {
  dark: {
    bg: '#080B16',
    surface: 'rgba(25, 32, 58, 0.48)',
    surface2: 'rgba(34, 43, 76, 0.56)',
    surface3: 'rgba(48, 59, 102, 0.68)',
    border: 'rgba(255, 255, 255, 0.12)',
    accent: '#818CF8',
    accent2: '#A78BFA',
    cyan: '#22D3EE',
    accentGrad: 'linear-gradient(135deg, #818CF8, #A78BFA)',
    text: '#F8FAFC',
    muted: '#94A3B8',
    ok: '#34D399',
    okSoft: 'rgba(52, 211, 153, 0.14)',
    warn: '#FBBF24',
    warnSoft: 'rgba(251, 191, 36, 0.14)',
    danger: '#FB7185',
    dangerSoft: 'rgba(251, 113, 133, 0.14)',
  },
  light: {
    bg: '#F5F8FF',
    surface: 'rgba(255, 255, 255, 0.48)',
    surface2: 'rgba(255, 255, 255, 0.68)',
    surface3: 'rgba(238, 242, 255, 0.85)',
    border: 'rgba(255, 255, 255, 0.65)',
    accent: '#6366F1',
    accent2: '#8B5CF6',
    cyan: '#0891B2',
    accentGrad: 'linear-gradient(135deg, #6366F1, #8B5CF6)',
    text: '#0F172A',
    muted: '#64748B',
    ok: '#059669',
    okSoft: 'rgba(5, 150, 105, 0.12)',
    warn: '#B45309',
    warnSoft: 'rgba(217, 119, 6, 0.14)',
    danger: '#E11D48',
    dangerSoft: 'rgba(225, 29, 72, 0.12)',
  },
  radii: {
    card: 18,
    control: 12,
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
      bold: 700,
      extrabold: 800,
    },
  },
  motion: {
    fastMs: 160,
    normalMs: 240,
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
    // ignore storage errors
  }
  const prefersDark =
    typeof window !== 'undefined' &&
    window.matchMedia &&
    window.matchMedia('(prefers-color-scheme: dark)').matches;
  const resolved: 'dark' | 'light' = mode === 'system' ? (prefersDark ? 'dark' : 'light') : mode;
  if (typeof document !== 'undefined') {
    document.documentElement.setAttribute('data-theme', resolved);
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', resolved === 'dark' ? '#080B16' : '#F5F8FF');
  }
  return resolved;
}
