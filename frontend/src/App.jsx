import { useCallback, useEffect, useRef, useState } from 'react';

const ADVERSARIAL_EXAMPLES = [
  { label: 'Tier Gap: Starter API limits', question: 'What are the API rate limits for the Starter plan?' },
  { label: 'Negation: Unlimited CSV rows', question: 'Can I export unlimited rows to CSV?' },
  { label: 'Ambiguous: What is the limit?', question: 'What is the limit?' },
  { label: 'Multi-part: Reset + Salesforce', question: 'How do I reset my password and connect to Salesforce?' },
];

const CHAT_STORAGE_KEY = 'solstice_docs_chat_session';

function loadSavedChatState() {
  try {
    const raw = window.sessionStorage.getItem(CHAT_STORAGE_KEY);
    if (!raw) return null;
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

function pct(value) {
  return `${Math.round((value ?? 0) * 100)}%`;
}

function renderHighlightedPassage(passage, spotlightSentences = []) {
  if (!passage) return null;
  if (!spotlightSentences || spotlightSentences.length === 0) {
    return <p className="passage-text">{passage}</p>;
  }

  let segments = [{ text: passage, highlighted: false }];
  for (const sentence of spotlightSentences) {
    if (!sentence) continue;
    const next = [];
    for (const seg of segments) {
      if (seg.highlighted) {
        next.push(seg);
        continue;
      }
      const idx = seg.text.indexOf(sentence);
      if (idx === -1) {
        next.push(seg);
      } else {
        if (idx > 0) next.push({ text: seg.text.slice(0, idx), highlighted: false });
        next.push({ text: sentence, highlighted: true });
        if (idx + sentence.length < seg.text.length) {
          next.push({ text: seg.text.slice(idx + sentence.length), highlighted: false });
        }
      }
    }
    segments = next;
  }

  return (
    <p className="passage-text">
      {segments.map((seg, i) =>
        seg.highlighted ? (
          <mark key={i} className="spotlight-mark">
            {seg.text}
          </mark>
        ) : (
          <span key={i}>{seg.text}</span>
        )
      )}
    </p>
  );
}

export default function App() {
  const [activeTab, setActiveTab] = useState('ask');
  const [config, setConfig] = useState(null);
  const [docs, setDocs] = useState([]);
  const [seedQuestions, setSeedQuestions] = useState([]);

  const [question, setQuestion] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [result, setResult] = useState(null);
  const [debugMode, setDebugMode] = useState(false);
  const [showInspector, setShowInspector] = useState(false);

  const [evalResult, setEvalResult] = useState(null);
  const [evalLoading, setEvalLoading] = useState(false);

  // Side chatbot drawer: always starts closed when page/tab opens;
  // sessionStorage keeps context only for the open tab and clears when closed & reopened.
  const [savedChat] = useState(() => loadSavedChatState());
  const [chatOpen, setChatOpen] = useState(false);
  const [chatSessionId, setChatSessionId] = useState(() => savedChat?.sessionId ?? '');
  const [chatMessages, setChatMessages] = useState(() => savedChat?.messages ?? []);
  const [chatHistory, setChatHistory] = useState(() => savedChat?.history ?? []);
  const [chatContext, setChatContext] = useState(() => savedChat?.context ?? { activeDocId: null, activeDocTitle: null, lastQuestion: null });
  const [chatInput, setChatInput] = useState('');
  const [chatLoading, setChatLoading] = useState(false);
  const chatEndRef = useRef(null);

  const abortRef = useRef(null);

  useEffect(() => {
    Promise.all([
      fetch('/api/config').then((r) => (r.ok ? r.json() : null)),
      fetch('/api/docs').then((r) => (r.ok ? r.json() : [])),
      fetch('/api/questions').then((r) => (r.ok ? r.json() : [])),
    ])
      .then(([cfg, docsData, qsData]) => {
        if (cfg) setConfig(cfg);
        setDocs(docsData);
        setSeedQuestions(qsData);
      })
      .catch(() => {});
  }, []);

  const askQuestion = useCallback(
    async (textOverride) => {
      const q = (textOverride ?? question).trim();
      if (!q) {
        setError('Please enter a question.');
        return;
      }

      if (abortRef.current) {
        abortRef.current.abort();
      }
      const controller = new AbortController();
      abortRef.current = controller;

      setLoading(true);
      setError('');
      try {
        const res = await fetch('/api/ask', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ question: q }),
          signal: controller.signal,
        });
        const data = await res.json();
        if (!res.ok) {
          throw new Error(data.error || `HTTP ${res.status}`);
        }
        setResult(data);
      } catch (err) {
        if (err.name !== 'AbortError') {
          setError(err instanceof Error ? err.message : 'Request failed');
        }
      } finally {
        if (abortRef.current === controller) {
          setLoading(false);
        }
      }
    },
    [question]
  );

  const runEvaluation = useCallback(async () => {
    setEvalLoading(true);
    try {
      const res = await fetch('/api/evaluate');
      const data = await res.json();
      setEvalResult(data);
    } finally {
      setEvalLoading(false);
    }
  }, []);

  useEffect(() => {
    if (activeTab === 'eval' && !evalResult && !evalLoading) {
      runEvaluation();
    }
  }, [activeTab, evalResult, evalLoading, runEvaluation]);

  useEffect(() => {
    try {
      if (chatMessages.length === 0 && !chatContext.activeDocTitle && !chatSessionId) {
        window.sessionStorage.removeItem(CHAT_STORAGE_KEY);
      } else {
        window.sessionStorage.setItem(
          CHAT_STORAGE_KEY,
          JSON.stringify({ sessionId: chatSessionId, messages: chatMessages, history: chatHistory, context: chatContext })
        );
      }
    } catch {
      // ignore storage quota errors
    }
  }, [chatSessionId, chatMessages, chatHistory, chatContext]);

  useEffect(() => {
    if (chatOpen) {
      chatEndRef.current?.scrollIntoView({ behavior: 'smooth' });
    }
  }, [chatMessages, chatOpen]);

  const sendChatMessage = useCallback(
    async (textOverride) => {
      const msg = (textOverride ?? chatInput).trim();
      if (!msg || chatLoading) return;

      setChatInput('');
      setChatMessages((prev) => [...prev, { role: 'user', text: msg }]);
      setChatLoading(true);
      try {
        const res = await fetch('/api/chat', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            sessionId: chatSessionId || null,
            message: msg,
            contextDocTitle: chatContext.activeDocTitle,
            contextQuestion: chatContext.lastQuestion,
            history: chatHistory.slice(-6),
          }),
        });
        const data = await res.json();
        if (!res.ok) {
          throw new Error(data.error || `HTTP ${res.status}`);
        }
        if (data.sessionId) setChatSessionId(data.sessionId);
        if (Array.isArray(data.history)) setChatHistory(data.history);
        if (data.activeDocTitle) {
          setChatContext({
            activeDocId: data.activeDocId,
            activeDocTitle: data.activeDocTitle,
            lastQuestion: data.status === 'ANSWERED' ? msg : chatContext.lastQuestion,
          });
        }
        setChatMessages((prev) => [
          ...prev,
          {
            role: 'bot',
            status: data.status,
            text: data.answer,
            irrelevant: Boolean(data.irrelevant),
            usedContext: Boolean(data.usedContext),
            resolvedQuestion: data.resolvedQuestion,
            sourceTitle: data.citations?.[0]?.title ?? null,
            sourceDocId: data.citations?.[0]?.docId ?? null,
            abstentionReason: data.abstentionReason ?? null,
          },
        ]);
      } catch (err) {
        setChatMessages((prev) => [
          ...prev,
          {
            role: 'bot',
            status: 'ERROR',
            text: err instanceof Error ? err.message : 'Unable to reach assistant.',
            irrelevant: false,
          },
        ]);
      } finally {
        setChatLoading(false);
      }
    },
    [chatInput, chatLoading, chatSessionId, chatHistory, chatContext]
  );

  const handleChatReset = async () => {
    const sid = chatSessionId;
    setChatMessages([]);
    setChatHistory([]);
    setChatContext({ activeDocId: null, activeDocTitle: null, lastQuestion: null });
    setChatSessionId('');
    try {
      window.sessionStorage.removeItem(CHAT_STORAGE_KEY);
    } catch {
      // ignore
    }
    if (sid) {
      fetch(`/api/chat/${encodeURIComponent(sid)}`, { method: 'DELETE' }).catch(() => {});
    }
  };

  const handleSubmit = (e) => {
    e.preventDefault();
    askQuestion();
  };

  const handleQuickAsk = (q) => {
    setActiveTab('ask');
    setQuestion(q);
    askQuestion(q);
  };

  const toggleDebugMode = () => {
    setDebugMode((prev) => {
      const next = !prev;
      setShowInspector(next);
      return next;
    });
  };

  const isIrrelevantResult = (res) =>
    res?.status === 'ABSTAINED' &&
    ((res.confidence ?? 0) < 0.2 ||
      (res.abstentionReason ?? '').toLowerCase().includes('irrelevant'));

  const customerStatusLabel = (status, res = null) => {
    if (status === 'ABSTAINED' && isIrrelevantResult(res)) {
      return 'Irrelevant / Out of Scope';
    }
    switch (status) {
      case 'ANSWERED':
        return 'Answer Found';
      case 'ABSTAINED':
        return 'Not Covered in Docs';
      case 'AMBIGUOUS':
        return 'Clarification Needed';
      case 'PARTIAL':
        return 'Partial Answer';
      default:
        return status;
    }
  };

  return (
    <div className="page">
      <header className="topbar">
        <div className="topbar-inner">
          <div>
            <div className="brand-eyebrow">Solstice Learning &bull; Support Knowledge Assistant</div>
            <h1>Docs Q&amp;A Assistant</h1>
          </div>
          <div className="meta-pills">
            {debugMode && config && (
              <>
                <span className="meta-pill">
                  {config.docCount} Docs &middot; {config.chunkCount} Chunks
                </span>
                <span className="meta-pill">
                  Gate: Conf &ge; {pct(config.confidenceThreshold)} &middot; Cov &ge; {pct(config.coverageThreshold)}
                </span>
                <span className={`meta-pill ${config.embeddingConfigured ? 'pill-accent' : ''}`}>
                  Retrieval: {config.embeddingConfigured ? `Hybrid RRF (${config.embeddingProvider})` : 'Lexical BM25'}
                </span>
                <span className={`meta-pill ${config.llmConfigured ? 'pill-accent' : ''}`}>
                  LLM: {config.llmConfigured ? `${config.llmProvider} ready` : 'Not configured (Extractive default)'}
                </span>
              </>
            )}
            <button
              type="button"
              className={`debug-toggle-btn ${debugMode ? 'active' : ''}`}
              onClick={toggleDebugMode}
              title="Toggle technical retrieval metrics, thresholds, and demo test chips"
            >
              {debugMode ? 'Demo / Debug: ON' : 'Demo / Debug'}
            </button>
          </div>
        </div>

        <nav className="tabs">
          <button
            type="button"
            className={`tab ${activeTab === 'ask' ? 'active' : ''}`}
            onClick={() => setActiveTab('ask')}
          >
            Ask Docs
          </button>
          <button
            type="button"
            className={`tab ${activeTab === 'eval' ? 'active' : ''}`}
            onClick={() => setActiveTab('eval')}
          >
            Seed Eval (5 Questions)
          </button>
          <button
            type="button"
            className={`tab ${activeTab === 'docs' ? 'active' : ''}`}
            onClick={() => setActiveTab('docs')}
          >
            Knowledge Base ({docs.length})
          </button>
        </nav>
      </header>

      <main className="main">
        {activeTab === 'ask' && (
          <>
            <section className="panel ask-panel">
              <form onSubmit={handleSubmit} className="ask-form">
                <input
                  type="text"
                  className="ask-input"
                  value={question}
                  maxLength={config?.maxQuestionChars ?? 500}
                  onChange={(e) => setQuestion(e.target.value)}
                  placeholder="Ask a plain-English question about Solstice Learning..."
                />
                <button type="submit" className="primary-btn" disabled={loading}>
                  {loading ? 'Searching...' : 'Ask'}
                </button>
              </form>

              <div className="chips-section">
                <div className="chips-label">
                  {debugMode ? 'Seed Questions (example_questions.json):' : 'Popular Questions:'}
                </div>
                <div className="chips">
                  {seedQuestions.map((sq) => (
                    <button
                      key={sq.question_id}
                      type="button"
                      className={`chip ${debugMode && sq.expected_doc_id === null ? 'chip-negative' : ''}`}
                      onClick={() => handleQuickAsk(sq.question)}
                    >
                      {debugMode && <strong>{sq.question_id}: </strong>}
                      {sq.question}
                    </button>
                  ))}
                </div>
              </div>

              {debugMode && (
                <div className="chips-section">
                  <div className="chips-label">Edge-Case &amp; Adversarial Checks:</div>
                  <div className="chips">
                    {ADVERSARIAL_EXAMPLES.map((ex) => (
                      <button
                        key={ex.label}
                        type="button"
                        className="chip chip-edge"
                        onClick={() => handleQuickAsk(ex.question)}
                      >
                        {ex.label}
                      </button>
                    ))}
                  </div>
                </div>
              )}
            </section>

            {error && (
              <section className="panel error-banner">
                <strong>Input Error:</strong> {error}
              </section>
            )}

            {result && (
              <section className="panel result-panel">
                <div className="result-header">
                  <div className="status-group">
                    <span className={`status-badge status-${isIrrelevantResult(result) && !debugMode ? 'irrelevant' : result.status.toLowerCase()}`}>
                      {debugMode ? result.status : customerStatusLabel(result.status, result)}
                    </span>
                    {(debugMode || showInspector) && (
                      <span className="meta-small">
                        Retriever: <strong>{result.retrievalMode}</strong>
                        {' · '}
                        Answer: <strong>{result.modeUsed}</strong>
                        {result.fallbackUsed ? ' (extractive fallback)' : ''}
                        {' · '}
                        {result.latencyMs} ms
                      </span>
                    )}
                  </div>
                  <button
                    type="button"
                    className="link-btn"
                    onClick={() => setShowInspector((s) => !s)}
                  >
                    {showInspector ? 'Hide Retrieval Inspector' : 'Show Retrieval Inspector'}
                  </button>
                </div>

                {result.policyNotice && (
                  <div className="notice-banner">{result.policyNotice}</div>
                )}

                {result.status === 'ANSWERED' && (
                  <div className="answer-box answer-ok">
                    <div className="answer-label">Direct Answer</div>
                    <p className="answer-text">{result.answer}</p>

                    {result.citations?.map((cit) => (
                      <div key={`${cit.docId}-${cit.chunkIndex}`} className="citation-card">
                        <div className="citation-header">
                          <span className="doc-pill">
                            {debugMode || showInspector ? `${cit.docId} · ${cit.title}` : `Source: ${cit.title}`}
                          </span>
                          {(debugMode || showInspector) && (
                            <span className="meta-small">
                              Chunk #{cit.chunkIndex} &middot; Confidence {pct(cit.confidence)}
                            </span>
                          )}
                        </div>
                        {renderHighlightedPassage(cit.excerpt, cit.spotlightSentences)}
                      </div>
                    ))}
                  </div>
                )}

                {result.status === 'ABSTAINED' && (
                  <div className="answer-box answer-abstained">
                    <div className="answer-label">
                      {isIrrelevantResult(result)
                        ? 'Irrelevant to Documentation'
                        : debugMode
                          ? 'Abstained (No Hallucination)'
                          : 'No Documentation Match'}
                    </div>
                    <p className="answer-text">{result.answer}</p>
                    {!debugMode && isIrrelevantResult(result) && (
                      <p className="abstention-reason">
                        This question appears irrelevant or outside Solstice Learning&apos;s documentation.
                      </p>
                    )}
                    {(debugMode || showInspector) && result.abstentionReason && (
                      <p className="abstention-reason">
                        <strong>Reason:</strong> {result.abstentionReason}
                      </p>
                    )}
                  </div>
                )}

                {result.status === 'AMBIGUOUS' && (
                  <div className="answer-box answer-ambiguous">
                    <div className="answer-label">Clarification Needed</div>
                    <p className="answer-text">{result.answer}</p>
                    <div className="disambig-list">
                      {result.citations?.map((cit) => (
                        <button
                          key={cit.docId}
                          type="button"
                          className="disambig-btn"
                          onClick={() => handleQuickAsk(`${cit.title}: ${result.question}`)}
                        >
                          <span>
                            {debugMode ? (
                              <>
                                <strong>{cit.docId}</strong> &mdash; {cit.title}
                              </>
                            ) : (
                              cit.title
                            )}
                          </span>
                          {(debugMode || showInspector) && (
                            <span className="meta-small">{pct(cit.confidence)} match</span>
                          )}
                        </button>
                      ))}
                    </div>
                  </div>
                )}

                {result.status === 'PARTIAL' && (
                  <div className="answer-box answer-partial">
                    <div className="answer-label">Multi-Part Breakdown</div>
                    <div className="subresults">
                      {result.subResults?.map((sub, idx) => (
                        <div key={idx} className="subresult-item">
                          <div className="subresult-head">
                            <span className={`status-badge status-${sub.status.toLowerCase()}`}>
                              {debugMode ? sub.status : customerStatusLabel(sub.status)}
                            </span>
                            <strong>{sub.subQuestion}</strong>
                          </div>
                          <p className="subresult-answer">{sub.answer}</p>
                          {sub.citations?.length > 0 && (
                            <span className="doc-pill">
                              {debugMode || showInspector
                                ? `${sub.citations[0].docId} · ${sub.citations[0].title}`
                                : `Source: ${sub.citations[0].title}`}
                            </span>
                          )}
                          {(debugMode || showInspector) && sub.abstentionReason && (
                            <p className="abstention-reason">{sub.abstentionReason}</p>
                          )}
                        </div>
                      ))}
                    </div>
                  </div>
                )}

                {showInspector && (
                  <div className="inspector">
                    <h3>Retrieval &amp; Confidence Inspector</h3>

                    <div className="gauge-block">
                      <div className="gauge-labels">
                        <span>
                          Confidence: <strong>{pct(result.confidence)}</strong>
                        </span>
                        <span className="muted">
                          Threshold: {pct(result.confidenceThreshold)} (Coverage floor:{' '}
                          {pct(result.coverageThreshold)})
                        </span>
                      </div>
                      <div className="gauge-track">
                        <div
                          className={`gauge-fill ${
                            result.confidence >= result.confidenceThreshold ? 'pass' : 'fail'
                          }`}
                          style={{ width: `${Math.min(100, Math.round((result.confidence ?? 0) * 100))}%` }}
                        />
                        <div
                          className="gauge-threshold-line"
                          style={{ left: `${Math.round((result.confidenceThreshold ?? 0.48) * 100)}%` }}
                          title="Abstention Threshold"
                        />
                      </div>
                    </div>

                    {result.breakdown && (
                      <div className="metrics-grid">
                        <div className="metric">
                          <span className="metric-label">BM25 Ratio</span>
                          <span className="metric-val">{pct(result.breakdown.bm25Ratio)}</span>
                        </div>
                        <div className="metric">
                          <span className="metric-label">Coverage</span>
                          <span className="metric-val">{pct(result.breakdown.coverage)}</span>
                        </div>
                        <div className="metric">
                          <span className="metric-label">Title Match</span>
                          <span className="metric-val">{pct(result.breakdown.titleScore)}</span>
                        </div>
                        <div className="metric">
                          <span className="metric-label">Semantic Cosine</span>
                          <span className="metric-val">{pct(result.breakdown.semanticScore)}</span>
                        </div>
                        <div className="metric">
                          <span className="metric-label">RRF Score</span>
                          <span className="metric-val">{pct(result.breakdown.rrfScore)}</span>
                        </div>
                        <div className="metric">
                          <span className="metric-label">Tier Factor</span>
                          <span className="metric-val">{result.breakdown.qualifierFactor}x</span>
                        </div>
                      </div>
                    )}

                    {result.tokenTraces?.length > 0 && (
                      <div className="trace-block">
                        <div className="trace-title">Query Token Trace</div>
                        <div className="token-pills">
                          {result.tokenTraces.map((tok, i) => (
                            <span
                              key={i}
                              className={`tok-pill tok-${tok.status.toLowerCase()}`}
                              title={`normalized: ${tok.normalized} (${tok.status})`}
                            >
                              {tok.original}
                              <small> · {tok.status.toLowerCase()}</small>
                            </span>
                          ))}
                        </div>
                      </div>
                    )}

                    {result.candidates?.length > 0 && (
                      <div className="candidates-block">
                        <div className="trace-title">Top Ranked Candidate Chunks</div>
                        <table className="data-table">
                          <thead>
                            <tr>
                              <th>Chunk</th>
                              <th>Title</th>
                              <th>Confidence</th>
                              <th>BM25</th>
                              <th>Semantic</th>
                              <th>RRF</th>
                              <th>Coverage</th>
                              <th>Tier</th>
                            </tr>
                          </thead>
                          <tbody>
                            {result.candidates.map((cand) => (
                              <tr key={cand.chunkId}>
                                <td>
                                  <code>{cand.chunkId}</code>
                                </td>
                                <td>{cand.title}</td>
                                <td>
                                  <strong>{pct(cand.confidence)}</strong>
                                </td>
                                <td>{pct(cand.bm25Ratio)}</td>
                                <td>{pct(cand.semanticScore)}</td>
                                <td>{pct(cand.rrfScore)}</td>
                                <td>{pct(cand.coverage)}</td>
                                <td>{cand.qualifierMismatch ? 'Mismatch' : 'OK'}</td>
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    )}
                  </div>
                )}
              </section>
            )}
          </>
        )}

        {activeTab === 'eval' && (
          <section className="panel">
            <div className="eval-header">
              <div>
                <h2>Seed Evaluation Suite</h2>
                <p className="muted">
                  Automated end-to-end check against <code>example_questions.json</code> (Q-1 through Q-5).
                </p>
              </div>
              <button
                type="button"
                className="primary-btn"
                onClick={runEvaluation}
                disabled={evalLoading}
              >
                {evalLoading ? 'Running...' : 'Re-run Evaluation'}
              </button>
            </div>

            {evalResult && (
              <>
                <div className={`eval-summary ${evalResult.allPassed ? 'eval-pass' : 'eval-fail'}`}>
                  <strong>
                    {evalResult.passed} / {evalResult.total} Passed
                  </strong>
                  <span>
                    {evalResult.allPassed
                      ? 'All answerable questions retrieved the right doc and Q-5 abstained safely.'
                      : 'Some cases did not match expected behavior.'}
                  </span>
                </div>

                <table className="data-table">
                  <thead>
                    <tr>
                      <th>ID</th>
                      <th>Question</th>
                      <th>Expected</th>
                      <th>Actual</th>
                      <th>Status</th>
                      <th>Conf.</th>
                      <th>Result</th>
                    </tr>
                  </thead>
                  <tbody>
                    {evalResult.results.map((row) => (
                      <tr key={row.questionId}>
                        <td>
                          <strong>{row.questionId}</strong>
                        </td>
                        <td>
                          <div>{row.question}</div>
                          <div className="muted small-preview">{row.answerPreview}</div>
                        </td>
                        <td>
                          <code>{row.expectedDocId ?? 'ABSTAIN'}</code>
                        </td>
                        <td>
                          <code>{row.actualDocId ?? 'ABSTAIN'}</code>
                        </td>
                        <td>
                          <span className={`status-badge status-${row.status.toLowerCase()}`}>
                            {row.status}
                          </span>
                        </td>
                        <td>{pct(row.confidence)}</td>
                        <td>
                          <span className={`eval-pill ${row.passed ? 'ok' : 'bad'}`}>
                            {row.passed ? 'PASS' : 'FAIL'}
                          </span>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </>
            )}
          </section>
        )}

        {activeTab === 'docs' && (
          <section className="panel">
            <h2>Indexed Documentation ({docs.length} Articles)</h2>
            <p className="muted">
              Loaded at startup from <code>docs.json</code> using sentence-aware chunking with 1-sentence overlap.
            </p>
            <div className="docs-grid">
              {docs.map((doc) => (
                <article key={doc.doc_id} className="doc-card">
                  <div className="doc-card-head">
                    <span className="doc-pill">{doc.doc_id}</span>
                    <h3>{doc.title}</h3>
                  </div>
                  <p>{doc.content}</p>
                  <button
                    type="button"
                    className="link-btn"
                    onClick={() => handleQuickAsk(`How does ${doc.title.toLowerCase()} work?`)}
                  >
                    Test a question on {doc.doc_id} &rarr;
                  </button>
                </article>
              ))}
            </div>
          </section>
        )}
      </main>

      {!chatOpen && (
        <button
          type="button"
          className="chat-launcher"
          onClick={() => setChatOpen(true)}
          aria-label="Open Docs Assistant Chat"
        >
          <span>Docs Helper Chat</span>
          {chatContext.activeDocTitle && <span className="chat-launcher-dot" title="Saved session context" />}
        </button>
      )}

      {chatOpen && (
        <aside className="chat-drawer" aria-label="Solstice Docs Helper Chatbot">
          <div className="chat-drawer-head">
            <div>
              <div className="chat-drawer-title">Docs Helper Chat</div>
              <div className="chat-drawer-sub">
                {chatContext.activeDocTitle
                  ? `Saved context: ${chatContext.activeDocTitle}`
                  : 'Tab session context (resets when browser closes)'}
              </div>
            </div>
            <div className="chat-drawer-actions">
              {chatMessages.length > 0 && (
                <button type="button" className="chat-head-btn" onClick={handleChatReset} title="End session and clear memory">
                  End Chat
                </button>
              )}
              <button
                type="button"
                className="chat-head-btn"
                onClick={() => setChatOpen(false)}
                aria-label="Close chat"
              >
                &times;
              </button>
            </div>
          </div>

          <div className="chat-messages">
            {chatMessages.length === 0 && (
              <div className="chat-empty">
                <p>
                  Ask a question or follow up on a topic — I remember the current topic while this tab stays open and reject unrelated questions.
                </p>
                <div className="chat-starter-chips">
                  <button
                    type="button"
                    className="chip"
                    onClick={() => sendChatMessage('What are the API rate limits for the Growth plan?')}
                  >
                    Growth plan API rate limits?
                  </button>
                  <button
                    type="button"
                    className="chip"
                    onClick={() => sendChatMessage('How do I reset my password?')}
                  >
                    How do I reset my password?
                  </button>
                </div>
              </div>
            )}

            {chatMessages.map((msg, idx) => (
              <div key={idx} className={`chat-msg chat-msg-${msg.role}`}>
                <div className={`chat-bubble chat-bubble-${msg.role} ${msg.irrelevant ? 'chat-bubble-irrelevant' : ''}`}>
                  {msg.role === 'bot' && msg.irrelevant && (
                    <div className="chat-tag chat-tag-irrelevant">Irrelevant / Out of Scope</div>
                  )}
                  {msg.role === 'bot' && msg.usedContext && !msg.irrelevant && (
                    <div className="chat-tag chat-tag-context">Used saved context</div>
                  )}
                  <div>{msg.text}</div>
                  {msg.role === 'bot' && msg.sourceTitle && (
                    <div className="chat-source-pill">Source: {msg.sourceTitle}</div>
                  )}
                  {msg.role === 'bot' && msg.status === 'ABSTAINED' && msg.abstentionReason && !msg.irrelevant && (
                    <div className="chat-reason">{msg.abstentionReason}</div>
                  )}
                </div>
              </div>
            ))}

            {chatLoading && (
              <div className="chat-msg chat-msg-bot">
                <div className="chat-bubble chat-bubble-bot muted">Thinking...</div>
              </div>
            )}
            <div ref={chatEndRef} />
          </div>

          <form
            className="chat-input-form"
            onSubmit={(e) => {
              e.preventDefault();
              sendChatMessage();
            }}
          >
            <input
              type="text"
              className="chat-input"
              value={chatInput}
              maxLength={config?.maxQuestionChars ?? 500}
              onChange={(e) => setChatInput(e.target.value)}
              placeholder={
                chatContext.activeDocTitle
                  ? `Follow up on ${chatContext.activeDocTitle} or ask new...`
                  : 'Ask about Solstice docs...'
              }
            />
            <button type="submit" className="chat-send-btn" disabled={chatLoading || !chatInput.trim()}>
              Send
            </button>
          </form>
        </aside>
      )}
    </div>
  );
}
