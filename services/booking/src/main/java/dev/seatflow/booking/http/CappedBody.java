package dev.seatflow.booking.http;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Reads at most {@code cap} bytes of a body, then cancels the stream: a larger body arrives as null (unusable), so
 * a misbehaving peer cannot make Booking buffer more than the cap.
 */
public final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final int cap;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    private java.util.concurrent.Flow.Subscription subscription;
    private boolean tooLarge;

    public CappedBody(int cap) {
        this.cap = cap;
    }

    @Override
    public CompletableFuture<byte[]> getBody() {
        return result;
    }

    @Override
    public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
        subscription = s;
        s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<java.nio.ByteBuffer> buffers) {
        if (tooLarge) {
            return;
        }
        for (java.nio.ByteBuffer buffer : buffers) {
            if (out.size() + buffer.remaining() > cap) {
                tooLarge = true;
                subscription.cancel();
                result.complete(null);
                return;
            }
            byte[] chunk = new byte[buffer.remaining()];
            buffer.get(chunk);
            out.write(chunk, 0, chunk.length);
        }
    }

    @Override
    public void onError(Throwable t) {
        result.completeExceptionally(t);
    }

    @Override
    public void onComplete() {
        result.complete(tooLarge ? null : out.toByteArray());
    }
}
