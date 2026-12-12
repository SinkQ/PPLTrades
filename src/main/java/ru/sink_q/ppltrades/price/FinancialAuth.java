package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import ru.sink_q.ppltrades.util.Json;

import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Network-thread-only cache for scoped credentials. There is no persistence or standard-token fallback. */
final class FinancialAuth {
    private static final long REFRESH_AFTER = TimeUnit.MINUTES.toNanos(9);
    private static final long RETRY_DELAY = TimeUnit.SECONDS.toNanos(30);

    record Binding(String origin, UUID profile) {
        String account() {
            return profile.toString().replace("-", "");
        }
    }

    @FunctionalInterface
    interface Proof {
        JsonObject verify() throws Exception;
    }

    @FunctionalInterface
    interface Request {
        HttpResponse<String> send(String bearer) throws Exception;
    }

    private final LongSupplier clock;
    private Binding binding;
    private String bearer;
    private long refreshAt;
    private AuthProof.Failure blocked;
    private long retryAt;

    FinancialAuth(LongSupplier clock) {
        this.clock = clock;
    }

    HttpResponse<String> send(Binding target, BooleanSupplier current, Proof proof, Request request,
                              boolean retryRead) throws Exception {
        requireCurrent(current);
        if (!target.equals(binding)) {
            binding = target;
            bearer = null;
            blocked = null;
        }
        HttpResponse<String> response = sendOnce(target, current, proof, request);
        if (response.statusCode() == 401 && retryRead) {
            response = sendOnce(target, current, proof, request);
            if (response.statusCode() == 401) {
                block(new AuthProof.Failure(401, "financial session rejected"));
            }
        }
        return response;
    }

    private HttpResponse<String> sendOnce(Binding target, BooleanSupplier current, Proof proof, Request request)
            throws Exception {
        requireCurrent(current);
        String token = token(target, current, proof);
        requireCurrent(current);
        HttpResponse<String> response = request.send(token);
        if (response.statusCode() == 401) {
            bearer = null;
        }
        if (!current.getAsBoolean()) {
            // The request may already have committed; do not report a pre-dispatch conflict.
            bearer = null;
            throw new AuthProof.Failure(0, "financial target or account changed after dispatch");
        }
        return response;
    }

    private String token(Binding target, BooleanSupplier current, Proof proof) throws Exception {
        long start = clock.getAsLong();
        if (bearer != null && start - refreshAt < 0) {
            return bearer;
        }
        bearer = null;
        if (blocked != null && start - retryAt < 0) {
            throw blocked;
        }
        try {
            JsonObject result = proof.verify();
            requireCurrent(current);
            String token = verifiedToken(target, result);
            if (clock.getAsLong() - start >= REFRESH_AFTER) {
                throw new AuthProof.Failure(502, "financial proof timed out");
            }
            refreshAt = start + REFRESH_AFTER;
            bearer = token;
            blocked = null;
            return token;
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception failure) {
            if (!current.getAsBoolean()) {
                throw new AuthProof.Failure(409, "financial target or account changed");
            }
            block(failure instanceof AuthProof.Failure known ? known
                    : new AuthProof.Failure(502, "financial proof failed"));
            throw blocked;
        }
    }

    private void block(AuthProof.Failure failure) {
        blocked = failure;
        retryAt = clock.getAsLong() + RETRY_DELAY;
    }

    static void requireCurrent(BooleanSupplier current) throws AuthProof.Failure {
        if (!current.getAsBoolean()) {
            throw new AuthProof.Failure(409, "financial target or account changed");
        }
    }

    private static String verifiedToken(Binding target, JsonObject result) throws AuthProof.Failure {
        if (!"financial".equals(Json.stringOrEmpty(result, "scope"))
                || Json.integer(result, "expiresIn", 600, 600) == null) {
            throw new AuthProof.Failure(502, "invalid financial session");
        }
        if (!target.account().equals(Json.stringOrEmpty(result, "uuid"))) {
            throw new AuthProof.Failure(401, "financial session account mismatch");
        }
        String token = Json.stringOrEmpty(result, "token");
        if (!AuthProof.validBearer(token)) {
            throw new AuthProof.Failure(502, "invalid financial session");
        }
        return token;
    }
}
