package com.caiostoduto.loginPhaseProxy.utils;

import com.caiostoduto.loginPhaseProxy.intercept.BackendInterceptor;
import com.caiostoduto.loginPhaseProxy.intercept.FrontendInterceptor;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginResponsePacket;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

public class ProxyLoginSession {

    // ConcurrentHashMap to prevent data races from frontend/backend event loops
    private static final ConcurrentMap<String, ProxyLoginSession> sessions = new ConcurrentHashMap<>();

    // Volatile so cross-thread reads always see the latest write
    public volatile FrontendInterceptor frontendBridge;
    public volatile BackendInterceptor backendBridge;

    private final String key;
    private final AtomicReference<State> state = new AtomicReference<>(State.FRONTEND_OPEN);
    private final Set<Integer> outstandingLoginPluginMessageIds = ConcurrentHashMap.newKeySet();

    private ProxyLoginSession(String key) {
        this.key = key;
    }

    /** Both ends know the player by name: Velocity sends the same name to the client and to the backend, while the UUIDs can differ. */
    private static String key(String username) {
        return Objects.requireNonNull(username, "username").toLowerCase(Locale.ROOT);
    }

    public enum State {
        FRONTEND_OPEN,
        BACKEND_LINKED,
        BACKEND_UNLINKED,
        CLOSED,
        FAILED,
    }

    /**
     * Called by FrontendInterceptor once it sees ServerLoginSuccess.
     * Creates the session and registers it so the backend can link to it.
     */
    public static ProxyLoginSession open(String username, FrontendInterceptor frontend) {
        Objects.requireNonNull(frontend, "frontend");

        ProxyLoginSession session = new ProxyLoginSession(key(username));
        session.frontendBridge = frontend;

        // putIfAbsent guards against the (unlikely) duplicate-name edge case
        ProxyLoginSession existing = sessions.putIfAbsent(session.key, session);
        if (existing != null) {
            // Session already existed — reuse it and just attach the frontend
            existing.frontendBridge = frontend;
            return existing;
        }

        return session;
    }

    /**
     * Called by BackendInterceptor once it sees the outbound ServerLoginPacket.
     * Links the backend to an existing session created by the frontend.
     *
     * @return the session, or null if the frontend has not registered one yet
     *         (caller must handle this case explicitly)
     */
    public static ProxyLoginSession link(String username, BackendInterceptor backend) {
        Objects.requireNonNull(backend, "backend");

        ProxyLoginSession session = sessions.get(key(username));
        if (session == null) {
            return null;
        }

        session.backendBridge = backend;
        session.transition(State.BACKEND_LINKED);
        return session;
    }

    /**
     * Called by BackendInterceptor once it sees the inbound ServerLoginSuccessPacket.
     * Unlinks the existing session's backend.
     */
    public void unlink() {
        this.backendBridge = null;
        transition(State.BACKEND_UNLINKED);
    }

    /**
     * Records a backend LoginPluginMessage id that must receive a client response.
     */
    public void trackLoginPluginMessageId(int id) {
        outstandingLoginPluginMessageIds.add(id);
    }

    public void trackLoginPluginMessage(LoginPluginMessagePacket packet) {
        trackLoginPluginMessageId(packet.getId());
    }

    /**
     * Marks a LoginPluginResponse id as handled.
     *
     * @return true if the id was outstanding and should be relayed to the backend
     */
    public boolean consumeLoginPluginMessageId(int id) {
        return outstandingLoginPluginMessageIds.remove(id);
    }

    public boolean consumeLoginPluginResponse(LoginPluginResponsePacket packet) {
        return consumeLoginPluginMessageId(packet.getId());
    }

    /**
     * Check if there are any outstanding that should be relayed to the backend
     *
     * @return true if there are any outstanding that should be relayed to the backend
     */
    public boolean hasOutstandingLoginPluginMessageIds() {
        return !outstandingLoginPluginMessageIds.isEmpty();
    }

    public Set<Integer> outstandingLoginPluginMessageIds() {
        return Set.copyOf(outstandingLoginPluginMessageIds);
    }

    /**
     * Removes this session from the registry. Safe to call from any thread.
     */
    public void close() {
        sessions.remove(this.key, this);
        outstandingLoginPluginMessageIds.clear();
        this.backendBridge = null;
        this.frontendBridge = null;
        state.set(State.CLOSED);
    }

    /**
     * Check if the BackendInterceptor already linked to this session
     * @return true if the BackendInterceptor already linked to this session
     */
    public boolean isBackendLinked() {
        return state.get() == State.BACKEND_LINKED && backendBridge != null;
    }

    /**
     * Transition from one state to another respecting an internal logic
     */
    private void transition(State nextState) {
        while (true) {
            State current = state.get();
            if (current == State.CLOSED || current == State.FAILED) {
                return;
            }
            if (state.compareAndSet(current, nextState)) {
                return;
            }
        }
    }
}
