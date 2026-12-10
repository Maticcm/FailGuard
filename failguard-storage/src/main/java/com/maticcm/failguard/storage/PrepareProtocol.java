package com.maticcm.failguard.storage;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import javax.net.ssl.SSLSocket;

/** One bounded prepare exchange over a mutually authenticated TLS socket. */
public final class PrepareProtocol {
    private static final int REQUEST_V1 = 0x46475031;
    private static final int RECEIPT_V1 = 0x46475231;
    private static final int READ_TIMEOUT_MILLIS = 5000;

    private PrepareProtocol() {
    }

    @FunctionalInterface
    public interface PrepareHandler {
        DurabilityReceipt prepare(TickMutation mutation) throws IOException, GeneralSecurityException;
    }

    /** Caller owns the connection and verifies the active node is authorized for this stream. */
    public static void serve(SSLSocket socket, StandbyPrepare standby) throws IOException, GeneralSecurityException {
        serve(socket, standby::prepare);
    }

    /** The handler must return a receipt only after the mutation is durable. */
    public static void serve(SSLSocket socket, PrepareHandler handler) throws IOException, GeneralSecurityException {
        if (socket.getUseClientMode() || !socket.getNeedClientAuth()) {
            throw new IllegalArgumentException("Standby requires mutual TLS");
        }
        handshake(socket);
        var input = new DataInputStream(socket.getInputStream());
        if (input.readInt() != REQUEST_V1) {
            throw new IOException("Unknown prepare protocol");
        }
        int size = input.readInt();
        if (size <= 0 || size > MutationCodec.MAX_BYTES) {
            throw new IOException("Invalid prepare request length");
        }
        TickMutation mutation;
        try {
            mutation = MutationCodec.decode(exact(input, size));
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid mutation encoding", error);
        }
        DurabilityReceipt receipt = handler.prepare(mutation);
        var output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        output.writeInt(RECEIPT_V1);
        output.write(receipt.digest());
        output.write(receipt.signature());
        output.flush();
    }

    /** The caller supplies a dedicated trust context and sets HTTPS endpoint identification. */
    public static DurabilityReceipt send(SSLSocket socket, TickMutation mutation, PublicKey standby)
            throws IOException, GeneralSecurityException {
        if (!socket.getUseClientMode()
                || !"HTTPS".equals(socket.getSSLParameters().getEndpointIdentificationAlgorithm())) {
            throw new IllegalArgumentException("Prepare client requires TLS endpoint identification");
        }
        handshake(socket);
        byte[] encoded = MutationCodec.encode(mutation);
        // Flush the complete small frame together instead of emitting each field as a TLS write.
        var output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        output.writeInt(REQUEST_V1);
        output.writeInt(encoded.length);
        output.write(encoded);
        output.flush();
        var input = new DataInputStream(socket.getInputStream());
        if (input.readInt() != RECEIPT_V1) {
            throw new IOException("Unknown durability receipt");
        }
        var receipt = new DurabilityReceipt(exact(input, DurabilityReceipt.DIGEST_BYTES),
                exact(input, DurabilityReceipt.SIGNATURE_BYTES));
        if (!receipt.verifies(mutation, standby)) {
            throw new GeneralSecurityException("Standby receipt does not match the requested mutation");
        }
        return receipt;
    }

    private static void handshake(SSLSocket socket) throws IOException {
        socket.setEnabledProtocols(new String[] { "TLSv1.3" });
        socket.setSoTimeout(READ_TIMEOUT_MILLIS);
        socket.startHandshake();
        socket.getSession().getPeerCertificates();
    }

    private static byte[] exact(DataInputStream input, int size) throws IOException {
        byte[] data = input.readNBytes(size);
        if (data.length != size) {
            throw new EOFException("Incomplete prepare message");
        }
        return data;
    }
}
