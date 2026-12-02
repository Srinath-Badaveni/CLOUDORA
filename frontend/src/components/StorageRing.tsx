import React, { useId } from 'react';

interface StorageRingProps {
  percent: number;
  size?: number;
  strokeWidth?: number;
  label?: string;
}

export const StorageRing: React.FC<StorageRingProps> = ({
  percent,
  size = 84,
  strokeWidth = 8,
  label,
}) => {
  const gradId = useId();
  const clamped = Math.max(0, Math.min(100, Math.round(percent)));
  const radius = (size - strokeWidth) / 2;
  const circumference = 2 * Math.PI * radius;
  const dashOffset = circumference - (clamped / 100) * circumference;
  const strokeColor =
    clamped >= 90 ? 'var(--danger)' : clamped >= 75 ? 'var(--warn)' : `url(#${gradId})`;

  return (
    <div
      style={{
        position: 'relative',
        width: size,
        height: size,
        flexShrink: 0,
        display: 'inline-flex',
        alignItems: 'center',
        justifyContent: 'center',
      }}
      role="progressbar"
      aria-valuenow={clamped}
      aria-valuemin={0}
      aria-valuemax={100}
      aria-label={label || `${clamped}% used`}
    >
      <svg width={size} height={size} style={{ transform: 'rotate(-90deg)' }}>
        <defs>
          <linearGradient id={gradId} x1="0%" y1="0%" x2="100%" y2="100%">
            <stop offset="0%" stopColor="var(--accent)" />
            <stop offset="100%" stopColor="var(--accent-2)" />
          </linearGradient>
        </defs>
        <circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          fill="none"
          stroke="var(--surface-2)"
          strokeWidth={strokeWidth}
        />
        <circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          fill="none"
          stroke={strokeColor}
          strokeWidth={strokeWidth}
          strokeLinecap="round"
          strokeDasharray={circumference}
          strokeDashoffset={dashOffset}
          style={{ transition: 'stroke-dashoffset var(--dur-normal) var(--ease-out)' }}
        />
      </svg>
      <span
        className="tabular-nums"
        style={{
          position: 'absolute',
          fontSize: size >= 80 ? 'var(--text-base)' : 'var(--text-xs)',
          fontWeight: 600,
          color: 'var(--text)',
        }}
      >
        {clamped}%
      </span>
    </div>
  );
};

interface ProgressBarProps {
  percent: number;
  tone?: 'accent' | 'ok' | 'warn' | 'danger';
  ariaLabel?: string;
}

export const ProgressBar: React.FC<ProgressBarProps> = ({
  percent,
  tone = 'accent',
  ariaLabel = 'Progress',
}) => {
  const clamped = Math.max(0, Math.min(100, percent));
  const toneClass = tone === 'accent' ? '' : `c-progress__fill--${tone}`;
  return (
    <div
      className="c-progress"
      role="progressbar"
      aria-valuenow={Math.round(clamped)}
      aria-valuemin={0}
      aria-valuemax={100}
      aria-label={ariaLabel}
    >
      <div className={`c-progress__fill ${toneClass}`.trim()} style={{ width: `${clamped}%` }} />
    </div>
  );
};
