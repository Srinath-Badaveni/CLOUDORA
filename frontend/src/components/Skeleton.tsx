import React from 'react';

interface SkeletonProps {
  width?: string | number;
  height?: string | number;
  borderRadius?: string | number;
}

export const Skeleton: React.FC<SkeletonProps> = ({
  width = '100%',
  height = 16,
  borderRadius = 'var(--radius-control)',
}) => (
  <div
    className="c-skeleton"
    aria-hidden="true"
    style={{ width, height, borderRadius }}
  />
);

export const FileListSkeleton: React.FC<{ count?: number }> = ({ count = 8 }) => (
  <div style={{ display: 'flex', flexDirection: 'column' }}>
    {Array.from({ length: count }).map((_, idx) => (
      <div
        key={idx}
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 12,
          height: 52,
          padding: '0 16px',
          borderBottom: '1px solid var(--border-subtle)',
        }}
      >
        <Skeleton width={20} height={20} borderRadius={6} />
        <Skeleton width={28} height={28} borderRadius={8} />
        <div style={{ flex: 1 }}>
          <Skeleton width={`${45 + ((idx * 17) % 35)}%`} height={14} />
        </div>
        <Skeleton width={64} height={12} />
      </div>
    ))}
  </div>
);

export const FileGridSkeleton: React.FC<{ count?: number }> = ({ count = 8 }) => (
  <div className="c-media-grid">
    {Array.from({ length: count }).map((_, idx) => (
      <div
        key={idx}
        style={{
          background: 'var(--surface)',
          border: '1px solid var(--border)',
          borderRadius: 'var(--radius-card)',
          overflow: 'hidden',
        }}
      >
        <Skeleton width="100%" height={148} borderRadius={0} />
        <div style={{ padding: 12, display: 'flex', flexDirection: 'column', gap: 8 }}>
          <Skeleton width="72%" height={14} />
          <Skeleton width="42%" height={12} />
        </div>
      </div>
    ))}
  </div>
);
