import React from 'react';
import { Search, X } from 'lucide-react';

interface SearchFieldProps {
  value: string;
  onChange: (value: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  inputRef?: React.RefObject<HTMLInputElement>;
}

export const SearchField: React.FC<SearchFieldProps> = ({
  value,
  onChange,
  placeholder = 'Search files...',
  ariaLabel = 'Search',
  inputRef,
}) => (
  <div className="c-search">
    <Search size={16} strokeWidth={1.75} className="c-search__icon" aria-hidden="true" />
    <input
      ref={inputRef}
      type="search"
      value={value}
      onChange={(e) => onChange(e.target.value)}
      placeholder={placeholder}
      aria-label={ariaLabel}
      className="c-input c-search__input"
    />
    {value && (
      <button
        type="button"
        aria-label="Clear search"
        onClick={() => onChange('')}
        className="c-search__clear"
      >
        <X size={14} strokeWidth={1.75} />
      </button>
    )}
  </div>
);
