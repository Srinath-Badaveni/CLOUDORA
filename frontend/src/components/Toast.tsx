import React, { createContext, useCallback, useContext, useState } from 'react';
import { AlertCircle, CheckCircle2, Info, X } from 'lucide-react';

export type ToastTone = 'info' | 'ok' | 'danger';

interface ToastItem {
  id: number;
  message: string;
  tone: ToastTone;
}

interface ToastContextValue {
  showToast: (message: string, tone?: ToastTone) => void;
}

const ToastContext = createContext<ToastContextValue>({ showToast: () => {} });

export const useToast = () => useContext(ToastContext);

export const ToastProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [toasts, setToasts] = useState<ToastItem[]>([]);

  const showToast = useCallback((message: string, tone: ToastTone = 'info') => {
    const id = Date.now() + Math.floor(Math.random() * 1000);
    setToasts((prev) => [...prev.slice(-3), { id, message, tone }]);
    window.setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, 3600);
  }, []);

  return (
    <ToastContext.Provider value={{ showToast }}>
      {children}
      <div className="c-toast-stack" aria-live="polite" aria-atomic="true">
        {toasts.map((t) => (
          <div
            key={t.id}
            className="c-toast"
            style={{
              borderColor:
                t.tone === 'ok'
                  ? 'var(--ok)'
                  : t.tone === 'danger'
                    ? 'var(--danger)'
                    : 'var(--border)',
            }}
          >
            {t.tone === 'ok' ? (
              <CheckCircle2 size={16} strokeWidth={1.75} color="var(--ok)" />
            ) : t.tone === 'danger' ? (
              <AlertCircle size={16} strokeWidth={1.75} color="var(--danger)" />
            ) : (
              <Info size={16} strokeWidth={1.75} color="var(--accent-2)" />
            )}
            <span style={{ flex: 1, fontSize: 'var(--text-xs)' }}>{t.message}</span>
            <button
              type="button"
              aria-label="Dismiss notification"
              onClick={() => setToasts((prev) => prev.filter((x) => x.id !== t.id))}
              style={{
                background: 'transparent',
                border: 'none',
                color: 'var(--muted)',
                cursor: 'pointer',
                padding: 2,
                display: 'inline-flex',
              }}
            >
              <X size={14} strokeWidth={1.75} />
            </button>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
};
