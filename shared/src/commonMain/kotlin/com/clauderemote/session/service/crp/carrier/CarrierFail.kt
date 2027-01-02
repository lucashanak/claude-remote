package com.clauderemote.session.service.crp.carrier

import java.io.IOException

/**
 * Why the network carrier of CRP/1 could not be opened, or ended before the daemon spoke (contract Q1/22 §3). It never says
 * "this device was revoked": in TLS 1.3 the client finishes its handshake before the server judged its certificate, and
 * whether the server's alert or only a broken pipe reaches the client is a race (Q1/22 V3: 34 of 40 were `Broken pipe`).
 */
internal enum class CarrierFail(val wire: String) {
    /** This device has no TLS 1.3 with ALPN (Android below API 29); found out before anything is dialed. */
    UNSUPPORTED("unsupported"),

    /** No TCP connection, or no WebSocket for another reason than an HTTP answer. */
    UNREACHABLE("unreachable"),

    /** The WebSocket's HTTP side answered something else than 101 (Access, the edge, a dead tunnel). */
    GATE("gate"),

    /** The server's key is none of the pinned ones. Never retried on its own: the pins or the server must change. */
    PIN_MISMATCH("pin-mismatch"),

    /** The handshake finished without `crp/1` agreed: whatever answers there is not crd's network entry. */
    ALPN("alpn"),

    /** The TLS handshake failed for any other reason. */
    TLS("tls"),

    /** The connection or the handshake did not finish within its limit. */
    TIMEOUT("timeout"),

    /** The handshake finished, but the connection ended before the daemon's whole magic came. */
    CLOSED_BEFORE_MAGIC("closed-before-magic"),
}

/**
 * A failure of the carrier, by its class alone. The original exception is dropped on purpose, not chained: its text may carry
 * a request header (OkHttp quotes an invalid header value, i.e. the access token) or words the other side chose.
 */
internal class CarrierException(val fail: CarrierFail) : IOException("crp carrier: ${fail.wire}")
