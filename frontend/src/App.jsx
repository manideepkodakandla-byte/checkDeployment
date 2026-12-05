import { useCallback, useEffect, useState } from 'react';

export default function App() {
  const [health, setHealth] = useState(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);

  const checkHealth = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      const response = await fetch('/api/health');
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`);
      }
      const data = await response.json();
      setHealth(data);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Request failed');
      setHealth(null);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    checkHealth();
  }, [checkHealth]);

  return (
    <main className="container">
      <section className="card">
        <h1>Spring Boot + React Starter — INAM</h1>
        <p className="subtitle">
          Java 21 &bull; Spring Boot &bull; React + Vite &bull; Cloud Run Ready
        </p>

        <div className="status-box">
          <div className="status-row">
            <span className="label">API Endpoint</span>
            <code>GET /api/health</code>
          </div>
          <div className="status-row">
            <span className="label">Status</span>
            {loading ? (
              <span className="badge pending">Checking...</span>
            ) : error ? (
              <span className="badge error">Error: {error}</span>
            ) : (
              <span className="badge ok">{health?.status}</span>
            )}
          </div>
          <div className="status-row">
            <span className="label">Timestamp</span>
            <span className="mono">{health?.timestamp ?? '—'}</span>
          </div>
        </div>

        <button onClick={checkHealth} disabled={loading}>
          {loading ? 'Checking...' : 'Refresh Health Check'}
        </button>
      </section>
    </main>
  );
}
