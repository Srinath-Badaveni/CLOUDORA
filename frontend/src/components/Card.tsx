import React from 'react';

interface CardProps extends React.HTMLAttributes<HTMLDivElement> {
  variant?: 'default' | 'compact' | 'elevated';
  elevated?: boolean;
}

export const Card: React.FC<CardProps> = ({ variant = 'default', elevated = false, className = '', children, ...rest }) => {
  const compactClass = variant === 'compact' ? 'c-card--compact' : '';
  const elevatedClass = variant === 'elevated' || elevated ? 'c-card--elevated' : '';
  return (
    <div className={`c-card ${compactClass} ${elevatedClass} ${className}`.trim()} {...rest}>
      {children}
    </div>
  );
};

export type StatusTone = 'ok' | 'warn' | 'danger' | 'muted' | 'accent';

interface StatusPillProps {
  tone?: StatusTone;
  dot?: boolean;
  children: React.ReactNode;
}

export const StatusPill: React.FC<StatusPillProps> = ({ tone = 'muted', dot = false, children }) => (
  <span className={`c-pill c-pill--${tone}`}>
    {dot && <span className="c-pill__dot" aria-hidden="true" />}
    {children}
  </span>
);
