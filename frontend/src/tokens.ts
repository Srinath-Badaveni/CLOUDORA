export type ThemeMode = 'system' | 'dark' | 'light';

export const cloudoraTokens = {
  dark: {
    bg: '#09090B',
    surface: '#111114',
    surface2: '#18181C',
    surface3: '#232329',
    border: 'rgba(255, 255, 255, 0.11)',
    accent: '#FAFAFA',
    onAccent: '#09090B',
    accent2: '#D4D4D8',
    cyan: '#E4E4E7',
    accentGrad: '#FAFAFA',
    text: '#FAFAFA',
    muted: '#9CA3AF',
    ok: '#22C55E',
    okSoft: 'rgba(34, 197, 94, 0.14)',
    warn: '#EAB308',
    warnSoft: 'rgba(234, 179, 8, 0.14)',
    danger: '#EF4444',
    dangerSoft: 'rgba(239, 68, 68, 0.14)',
  },
  light: {
    bg: '#FFFFFF',
    surface: '#FAFAFA',
    surface2: '#F4F4F5',
    surface3: '#E4E4E7',
    border: 'rgba(9, 9, 11, 0.10)',
    accent: '#09090B',
    onAccent: '#FFFFFF',
    accent2: '#3F3F46',
    cyan: '#18181B',
    accentGrad: '#09090B',
    text: '#09090B',
    muted: '#52525B',
    ok: '#16A34A',
    okSoft: 'rgba(22, 163, 74, 0.12)',
    warn: '#B45309',
    warnSoft: 'rgba(180, 83, 9, 0.12)',
    danger: '#DC2626',
    dangerSoft: 'rgba(220, 38, 38, 0.12)',
  },
  radii: {
    card: 12,
    control: 8,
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
    fastMs: 140,
    normalMs: 200,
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
    if (meta) meta.setAttribute('content', resolved === 'dark' ? '#09090B' : '#FFFFFF');
  }
  return resolved;
}
