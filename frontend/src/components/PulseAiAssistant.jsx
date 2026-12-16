import React, { useState, useEffect, useRef } from 'react';
import { useAuth } from '../context/AuthContext';
import { aiAssistantApi, bankIngestionApi } from '../lib/api';
import './PulseAiAssistant.css';

export default function PulseAiAssistant() {
  const { isAuthenticated } = useAuth();

  const [isOpen, setIsOpen] = useState(false);
  const [showKeyModal, setShowKeyModal] = useState(false);
  const [geminiApiKey, setGeminiApiKey] = useState(
    () => localStorage.getItem('gemini_api_key') || ''
  );
  const [language, setLanguage] = useState('en');
  const [messages, setMessages] = useState([
    {
      sender: 'ai',
      text: 'Namaste! I am your **Pulse AI Financial Instructor & Wealth Copilot (Powered by Google Gemini)**. Grounded in Certified Financial Planning (CFP) principles, I can evaluate major purchase feasibility, Sinking Fund vs. EMI trade-offs, 50/30/20 budget diagnostics, or goal compounding. You can also type natural entries like *"spent 450 on lunch"* to record transactions!',
      timestamp: 'Just now',
    },
  ]);
  const [inputValue, setInputValue] = useState('');
  const [loading, setLoading] = useState(false);
  const [stagedTxn, setStagedTxn] = useState(null);
  const [isRecording, setIsRecording] = useState(false);

  const messagesEndRef = useRef(null);

  useEffect(() => {
    if (isOpen) {
      messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
    }
  }, [messages, isOpen]);

  if (!isAuthenticated) return null;

  async function handleSendMessage(textToSend) {
    const text = (textToSend || inputValue).trim();
    if (!text) return;

    const userMsg = {
      sender: 'user',
      text,
      timestamp: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
    };

    setMessages((prev) => [...prev, userMsg]);
    setInputValue('');
    setLoading(true);

    try {
      const storedKey = localStorage.getItem('gemini_api_key') || geminiApiKey || null;
      const response = await aiAssistantApi.chat({
        message: text,
        language,
        conversationHistory: messages.map((m) => `${m.sender}: ${m.text}`),
        apiKey: storedKey ? storedKey.trim() : null,
      });

      const aiMsg = {
        sender: 'ai',
        text: response.reply,
        timestamp: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
        quickPrompts: response.suggestedQuickPrompts,
        stagedTxn: response.stagedTransaction,
        intent: response.intent,
      };

      if (response.stagedTransaction) {
        setStagedTxn(response.stagedTransaction);
      }

      setMessages((prev) => [...prev, aiMsg]);
    } catch (err) {
      setMessages((prev) => [
        ...prev,
        {
          sender: 'ai',
          text: '⚠️ Unable to process your query right now. Please check connectivity or try again.',
          timestamp: 'Just now',
        },
      ]);
    } finally {
      setLoading(false);
    }
  }

  async function handleConfirmStagedTxn(txn) {
    if (!txn) return;
    try {
      await bankIngestionApi.batchImport({ transactions: [txn] });
      setStagedTxn(null);
      setMessages((prev) => [
        ...prev,
        {
          sender: 'ai',
          text: `🎉 **Successfully recorded!** ₹${txn.amount} for **${txn.merchant}** has been added to your ledger under **${txn.suggestedCategory}**.`,
          timestamp: 'Just now',
        },
      ]);
    } catch (err) {
      alert('Could not save transaction: ' + (err.message || 'Error'));
    }
  }

  function handleSaveGeminiKey() {
    const trimmed = geminiApiKey.trim();
    if (trimmed) {
      localStorage.setItem('gemini_api_key', trimmed);
    } else {
      localStorage.removeItem('gemini_api_key');
    }
    setShowKeyModal(false);
  }

  function handleVoiceInput() {
    const SpeechRecognition = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SpeechRecognition) {
      alert('Voice speech recognition is not supported in this browser. Please type your message.');
      return;
    }

    const recognition = new SpeechRecognition();
    recognition.lang = language === 'hi' ? 'hi-IN' : language === 'mr' ? 'mr-IN' : 'en-IN';
    recognition.interimResults = false;

    recognition.onstart = () => {
      setIsRecording(true);
    };

    recognition.onresult = (e) => {
      const transcript = e.results[0][0].transcript;
      setInputValue(transcript);
      setIsRecording(false);
    };

    recognition.onerror = () => {
      setIsRecording(false);
    };

    recognition.onend = () => {
      setIsRecording(false);
    };

    recognition.start();
  }

  return (
    <>
      {/* Floating Trigger Button */}
      <button
        type="button"
        className="pulse-ai-trigger-btn"
        onClick={() => setIsOpen(!isOpen)}
        title="Open Pulse AI Conversational Financial Assistant"
        id="pulse-ai-trigger"
      >
        <div className="pulse-ai-trigger-icon">✨</div>
        <span className="pulse-ai-trigger-label">Ask Gemini AI</span>
        <span className="pulse-ai-live-beacon" />
      </button>

      {/* Floating Chat Modal */}
      {isOpen && (
        <div className="pulse-ai-chat-window" role="dialog" aria-modal="true" aria-label="Pulse AI Assistant">
          <div className="pulse-ai-header">
            <div className="pulse-ai-header-left">
              <div className="pulse-ai-avatar">✨</div>
              <div>
                <strong>Pulse AI (Google Gemini)</strong>
                <span className="pulse-ai-status">
                  {geminiApiKey ? '● Gemini Connected' : '● Smart Wealth Copilot'}
                </span>
              </div>
            </div>

            <div className="pulse-ai-header-right">
              {/* Gemini Key Config Toggle */}
              <button
                type="button"
                className={`pulse-ai-key-btn ${geminiApiKey ? 'has-key' : ''}`}
                onClick={() => setShowKeyModal(!showKeyModal)}
                title="Google Gemini API Key Settings"
              >
                🔑 Key
              </button>

              {/* Language Selector */}
              <div className="pulse-ai-lang-select">
                <button
                  type="button"
                  className={language === 'en' ? 'active' : ''}
                  onClick={() => setLanguage('en')}
                  title="English"
                >
                  EN
                </button>
                <button
                  type="button"
                  className={language === 'hi' ? 'active' : ''}
                  onClick={() => setLanguage('hi')}
                  title="Hindi (हिंदी)"
                >
                  हिंदी
                </button>
                <button
                  type="button"
                  className={language === 'mr' ? 'active' : ''}
                  onClick={() => setLanguage('mr')}
                  title="Marathi (मराठी)"
                >
                  मराठी
                </button>
              </div>

              <button
                type="button"
                className="pulse-ai-close-btn"
                onClick={() => setIsOpen(false)}
                title="Close Assistant"
              >
                ✕
              </button>
            </div>
          </div>

          {/* Inline Gemini Key Config Box */}
          {showKeyModal && (
            <div className="pulse-ai-gemini-box">
              <div className="gemini-box-header">
                <span>✨ Google Gemini Setup</span>
                <button type="button" onClick={() => setShowKeyModal(false)}>✕</button>
              </div>
              <p className="gemini-box-desc">
                Provide your Google Gemini API key to enable open-ended generative AI conversations.
              </p>
              <div className="gemini-box-input-row">
                <input
                  type="password"
                  placeholder="Paste AIzaSy... API Key"
                  value={geminiApiKey}
                  onChange={(e) => setGeminiApiKey(e.target.value)}
                />
                <button type="button" onClick={handleSaveGeminiKey} className="gemini-save-btn">
                  Save
                </button>
              </div>
              <div className="gemini-box-links">
                <a
                  href="https://aistudio.google.com/app/apikey"
                  target="_blank"
                  rel="noopener noreferrer"
                  className="gemini-get-link"
                >
                  Get free key at Google AI Studio ↗
                </a>
                {geminiApiKey && (
                  <button
                    type="button"
                    className="gemini-clear-btn"
                    onClick={() => {
                      setGeminiApiKey('');
                      localStorage.removeItem('gemini_api_key');
                    }}
                  >
                    Clear Key
                  </button>
                )}
              </div>
            </div>
          )}

          <div className="pulse-ai-body">
            {messages.map((m, idx) => (
              <div key={idx} className={`pulse-ai-bubble-row ${m.sender}`}>
                {m.sender === 'ai' && <div className="pulse-ai-mini-avatar">✨</div>}
                <div className="pulse-ai-bubble">
                  {m.intent === 'GEMINI_AI_RESPONSE' && (
                    <div className="gemini-badge">
                      <span>✨ Google Gemini Flash</span>
                    </div>
                  )}
                  <div
                    className="pulse-ai-text"
                    style={{ whiteSpace: 'pre-line' }}
                  >
                    {m.text}
                  </div>
                  <span className="pulse-ai-time">{m.timestamp}</span>

                  {/* Staged Transaction Card */}
                  {m.stagedTxn && (
                    <div className="pulse-ai-staged-card">
                      <div className="staged-card-badge">✨ Ready to Record</div>
                      <div className="staged-card-details">
                        <strong>₹{m.stagedTxn.amount}</strong> • {m.stagedTxn.merchant}
                        <span className="staged-category">{m.stagedTxn.suggestedCategory}</span>
                      </div>
                      <button
                        type="button"
                        className="staged-confirm-btn"
                        onClick={() => handleConfirmStagedTxn(m.stagedTxn)}
                      >
                        ✓ Confirm & Save Transaction
                      </button>
                    </div>
                  )}

                  {/* Quick follow up chips */}
                  {m.quickPrompts && (
                    <div className="pulse-ai-chips">
                      {m.quickPrompts.map((chip, cIdx) => (
                        <button
                          key={cIdx}
                          type="button"
                          className="pulse-ai-chip-btn"
                          onClick={() => handleSendMessage(chip)}
                        >
                          {chip}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              </div>
            ))}

            {loading && (
              <div className="pulse-ai-bubble-row ai">
                <div className="pulse-ai-mini-avatar">✨</div>
                <div className="pulse-ai-bubble loading-bubble">
                  <div className="pulse-ai-typing">
                    <span />
                    <span />
                    <span />
                  </div>
                  <small style={{ color: '#6366f1', display: 'block', marginTop: '4px' }}>
                    Gemini AI analyzing cash flow & options...
                  </small>
                </div>
              </div>
            )}

            <div ref={messagesEndRef} />
          </div>

          {/* Quick Prompts Bar */}
          <div className="pulse-ai-quick-bar">
            <span className="quick-bar-label">Try:</span>
            <button
              type="button"
              onClick={() => handleSendMessage('What should my plan for buying 2 lakh phone?')}
            >
              Plan 2 lakh phone purchase
            </button>
            <button
              type="button"
              onClick={() => handleSendMessage('Can I afford a bike EMI of ₹6,500?')}
            >
              Can I afford bike EMI?
            </button>
            <button
              type="button"
              onClick={() => handleSendMessage('Why was my spending high in September?')}
            >
              Spending analysis
            </button>
          </div>

          {/* Footer Input Form */}
          <form
            className="pulse-ai-footer"
            onSubmit={(e) => {
              e.preventDefault();
              handleSendMessage();
            }}
          >
            <input
              type="text"
              placeholder="Ask about EMI, purchase plans, or 'spent 450 on lunch'..."
              value={inputValue}
              onChange={(e) => setInputValue(e.target.value)}
              disabled={loading}
              aria-label="Ask Pulse AI"
            />

            <button
              type="button"
              className={`pulse-ai-voice-btn ${isRecording ? 'recording' : ''}`}
              onClick={handleVoiceInput}
              title={isRecording ? 'Listening...' : 'Voice input (Mic)'}
              aria-label="Voice Input"
            >
              🎙️
            </button>

            <button
              type="submit"
              className="pulse-ai-send-btn"
              disabled={loading || !inputValue.trim()}
              title="Send Message"
              aria-label="Send Message"
            >
              ➔
            </button>
          </form>
        </div>
      )}
    </>
  );
}
