import React from 'react';
import { User } from '../types';

interface Props {
  user: User;
  onLogout: () => void;
}

export const SettingsPage: React.FC<Props> = ({ user, onLogout }) => {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <div className="card">
        <h3 style={{ marginTop: 0 }}>Account & Session</h3>
        <p style={{ fontSize: '0.9rem' }}>
          Signed in as <strong>{user.displayName}</strong> ({user.email}) — Role: <code>{user.role}</code>
        </p>
        <button className="btn-danger" onClick={onLogout}>
          Sign Out
        </button>
      </div>

      <div className="card">
        <h3 style={{ marginTop: 0 }}>Storage & Relay Architecture</h3>
        <ul style={{ color: 'var(--muted)', fontSize: '0.88rem', lineHeight: 1.7, paddingLeft: 18 }}>
          <li>Original files are stored exclusively on your paired Redmi 9 Power (Internal Storage & Portable microSD).</li>
          <li>Render acts only as a stateless HTTPS/WSS streaming relay (4 MB chunks) and PostgreSQL metadata cache.</li>
          <li>Internal storage and microSD volumes remain strictly independent and are never merged.</li>
          <li>All passwords and device tokens are hashed with Argon2id.</li>
        </ul>
      </div>
    </div>
  );
};
