import { useState, useEffect, useRef } from 'react';
import { AlertTriangle, ShieldCheck, ShieldAlert, Power, RotateCcw, PauseCircle, PlayCircle } from 'lucide-react';
import './SafetyStatus.css';
import { CONFIG } from '../config';

interface HeartbeatResponse {
    status: string;
    components: Record<string, number>; // values are seconds since last beat
}

interface PanicResult {
    status: string;
    success?: boolean;
    alpacaOrdersError?: string;
    alpacaPositionsError?: string;
    alpacaPositions?: Array<{ symbol: string; quantity: number; status: string }>;
    reason?: string;
}

export const SafetyStatus = () => {
    const [status, setStatus]               = useState<'ok' | 'critical' | 'unknown'>('unknown');
    const [components, setComponents]       = useState<Record<string, number>>({});
    const [showConfirm, setShowConfirm]     = useState(false);
    const [panicTriggered, setPanicTriggered] = useState(false);
    const [emergencyActive, setEmergencyActive] = useState(false);
    const [panicResult, setPanicResult]     = useState<PanicResult | null>(null);
    const [tradingPaused, setTradingPaused] = useState(false);
    // Stored only in component memory. Never in localStorage, URLs or logs.
    const adminToken = useRef<string | null>(null);
    const adminPost = async (endpoint: string): Promise<Response> => {
        if (!adminToken.current) {
            adminToken.current = window.prompt('Enter TRADING_ADMIN_TOKEN for protected trading actions:');
        }
        if (!adminToken.current) throw new Error('Admin token required; no trading command was sent');
        const response = await fetch(`${CONFIG.API_BASE_URL}${endpoint}`, {
            method: 'POST',
            headers: { Authorization: `Bearer ${adminToken.current}` },
        });
        if (response.status === 401) {
            adminToken.current = null;
            throw new Error('Unauthorized. Check TRADING_ADMIN_TOKEN.');
        }
        if (!response.ok) {
            throw new Error(`Trading command refused by server: HTTP ${response.status}`);
        }
        return response;
    };

    useEffect(() => {
        const fetchStatus = async () => {
            try {
                const [hbRes, emRes, pauseRes] = await Promise.all([
                    fetch(`${CONFIG.API_BASE_URL}/api/heartbeat`),
                    fetch(`${CONFIG.API_BASE_URL}/api/emergency/status`),
                    fetch(`${CONFIG.API_BASE_URL}/api/trading/paused`),
                ]);

                if (hbRes.ok) {
                    const data: HeartbeatResponse = await hbRes.json();
                    // Backend returns seconds. Healthy = last beat within 120 seconds.
                    const isHealthy = Object.values(data.components).every(s => s < 120);
                    setStatus(isHealthy ? 'ok' : 'critical');
                    setComponents(data.components);
                } else {
                    setStatus('critical');
                }

                if (emRes.ok) {
                    const emData = await emRes.json();
                    setEmergencyActive(emData.triggered);
                }

                if (pauseRes.ok) {
                    const pauseData = await pauseRes.json();
                    setTradingPaused(pauseData.paused);
                }
            } catch {
                setStatus('critical');
            }
        };

        const interval = setInterval(fetchStatus, 2000);
        fetchStatus();
        return () => clearInterval(interval);
    }, []);

    const handlePanic = async () => {
        try {
            const response = await adminPost('/api/emergency/panic?reason=manual_ui');
            const result: PanicResult = await response.json();
            setPanicResult(result);
            setPanicTriggered(true);
            setEmergencyActive(result.status === 'triggered' || result.status === 'already_triggered');
            setShowConfirm(false);
        } catch (error) {
            console.error('Failed to trigger panic:', error);
            alert('PANIC REQUEST NOT CONFIRMED. Verify broker positions and admin token.');
        }
    };

    const handleReset = async () => {
        try {
            await adminPost('/api/emergency/reset');
            setEmergencyActive(false);
            setPanicTriggered(false);
            setPanicResult(null);
        } catch (error) {
            console.error('Failed to reset emergency:', error);
            alert('FAILED TO RESET: CHECK CONSOLE');
        }
    };

    const handlePauseToggle = async () => {
        try {
            const endpoint = tradingPaused ? '/api/trading/resume' : '/api/trading/pause';
            await adminPost(endpoint);
            setTradingPaused(prev => !prev);
        } catch (error) {
            console.error('Failed to toggle pause:', error);
        }
    };

    // Determine display state (emergency overrides pause overrides normal)
    const indicatorClass = emergencyActive ? 'emergency' : tradingPaused ? 'paused' : status;

    return (
        <div className="safety-status-container">
            {/* Heartbeat Indicator */}
            <div className={`heartbeat-indicator ${indicatorClass}`}>
                {emergencyActive ? (
                    <AlertTriangle size={20} className="icon-pulse-fast" />
                ) : tradingPaused ? (
                    <PauseCircle size={20} />
                ) : status === 'ok' ? (
                    <ShieldCheck size={20} className="icon-pulse-slow" />
                ) : (
                    <ShieldAlert size={20} className="icon-pulse-fast" />
                )}
                <span className="status-text">
                    {emergencyActive ? 'EMERGENCY ACTIVE'
                        : tradingPaused ? 'TRADING PAUSED'
                        : status === 'ok' ? 'SYSTEM SECURE'
                        : 'SYSTEM CRITICAL'}
                </span>

                {/* Tooltip: component health */}
                <div className="status-tooltip">
                    <h4>Component Health</h4>
                    {Object.entries(components).map(([name, secs]) => (
                        <div key={name} className="component-row">
                            <span className="name">{name}</span>
                            <span className={`latency ${secs < 10 ? 'good' : 'bad'}`}>
                                {secs}s ago
                            </span>
                        </div>
                    ))}
                    {Object.keys(components).length === 0 && (
                        <div className="no-data">No heartbeat data</div>
                    )}
                </div>
            </div>

            {/* Pause / Resume Button */}
            {!emergencyActive && (
                <button
                    className={`pause-button ${tradingPaused ? 'paused' : ''}`}
                    onClick={handlePauseToggle}
                    title={tradingPaused ? 'Resume trading (re-enable new entries)' : 'Pause trading (hold positions, no new entries)'}
                >
                    {tradingPaused
                        ? <><PlayCircle size={16} /> RESUME</>
                        : <><PauseCircle size={16} /> PAUSE</>}
                </button>
            )}

            {/* Panic / Reset Buttons */}
            {emergencyActive ? (
                <button
                    className="reset-button"
                    onClick={handleReset}
                    title="Reset Emergency Protocol"
                >
                    <RotateCcw size={16} /> RESET
                </button>
            ) : !showConfirm ? (
                <button
                    className={`panic-button ${status === 'critical' ? 'suggested' : ''}`}
                    onClick={() => setShowConfirm(true)}
                    title="Halt new entries and request exits where the broker order book is clear"
                >
                    <Power size={16} /> PANIC
                </button>
            ) : (
                <div className="panic-confirm">
                    <span className="confirm-text">CONFIRM FLATTEN?</span>
                    <button className="confirm-yes" onClick={handlePanic}>YES</button>
                    <button className="confirm-no" onClick={() => setShowConfirm(false)}>NO</button>
                </div>
            )}

            {panicTriggered && panicResult && (
                <div className="panic-overlay" onClick={() => setPanicTriggered(false)}>
                    <div className="panic-message" onClick={(e) => e.stopPropagation()}>
                        <AlertTriangle size={48} />
                        <h2>{panicResult.success ? 'BROKER ACCOUNT FLAT' : 'FLATTENING UNCONFIRMED'}</h2>
                        {panicResult.alpacaOrdersError && <p>{panicResult.alpacaOrdersError}</p>}
                        {panicResult.alpacaPositionsError && <p>{panicResult.alpacaPositionsError}</p>}

                        {panicResult.alpacaPositions && panicResult.alpacaPositions.length > 0 && (
                            <div className="positions-closed">
                                <h4>Alpaca Positions:</h4>
                                {panicResult.alpacaPositions.map((pos, i) => (
                                    <div key={i} className={`position-item ${pos.status === 'filled' ? 'success' : 'failed'}`}>
                                        {pos.symbol}: {pos.quantity} shares — {pos.status}
                                    </div>
                                ))}
                            </div>
                        )}

                        {panicResult.success && !panicResult.alpacaPositions?.length && (
                            <p>No open positions to close.</p>
                        )}

                        <button className="dismiss-btn" onClick={() => setPanicTriggered(false)}>
                            DISMISS
                        </button>
                    </div>
                </div>
            )}
        </div>
    );
};
