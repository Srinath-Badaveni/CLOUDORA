import React from 'react';

export type ButtonVariant = 'primary' | 'secondary' | 'ghost' | 'danger';
export type ButtonSize = 'sm' | 'md' | 'lg';

interface ButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: ButtonVariant;
  size?: ButtonSize;
  loading?: boolean;
}

export const Button: React.FC<ButtonProps> = ({
  variant = 'secondary',
  size = 'md',
  loading = false,
  className = '',
  disabled,
  children,
  type = 'button',
  ...rest
}) => {
  const sizeClass = size === 'sm' ? 'c-btn--sm' : size === 'lg' ? 'c-btn--lg' : '';
  return (
    <button
      type={type}
      disabled={disabled || loading}
      className={`c-btn c-btn--${variant} ${sizeClass} ${className}`.trim()}
      {...rest}
    >
      {children}
    </button>
  );
};

interface IconButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: 'secondary' | 'ghost' | 'danger';
  'aria-label': string;
}

export const IconButton: React.FC<IconButtonProps> = ({
  variant = 'secondary',
  className = '',
  type = 'button',
  children,
  ...rest
}) => {
  const vClass = variant === 'ghost' ? 'c-icon-btn--ghost' : variant === 'danger' ? 'c-icon-btn--danger' : '';
  return (
    <button
      type={type}
      className={`c-icon-btn ${vClass} ${className}`.trim()}
      {...rest}
    >
      {children}
    </button>
  );
};
