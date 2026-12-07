//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
// (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
// publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
// MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
// ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
// THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.


package io.approov.service.retrofit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * An attempt that OkHttp or the app rebuilt (a redirect, an Authenticator retry, a URL changed after the
 * Approov interceptor) has its protection stripped and applied again, and the processed request callback of
 * the mutator the request was first processed with is called again for it, whatever that mutator answers to
 * supportsProtectionRefresh. So a mutator that moves the token to a header of its own keeps that header on
 * every attempt. Only the stale protection refresh depends on supportsProtectionRefresh.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class RebuiltAttemptMutator371Test {
    private static final String RENAMED = "Attestation";

    private TwoOriginFixture fixture;

    // moves the token from the default header to a header of its own, and tells the layer so
    static Request rename(Request request, ApproovRequestMutations changes) {
        String token = request.header("Approov-Token");
        if (token == null)
            return request;
        changes.setTokenHeaderKey(RENAMED);
        return request.newBuilder().removeHeader("Approov-Token").header(RENAMED, token).build();
    }

    // a mutator that renames the token header, counts the calls to its processed request hook and does not
    // override supportsProtectionRefresh, so it does not support a stale refresh
    static final class RenamingMutator implements ApproovServiceMutator {
        final AtomicInteger processed = new AtomicInteger();

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
            processed.incrementAndGet();
            return rename(request, changes);
        }
    }

    private void start(ApproovServiceMutator mutator, OkHttpClient.Builder builder) throws Exception {
        fixture = new TwoOriginFixture(true);
        ApproovService.reset();
        RecordingSdk.install();
        fixture.initialize();
        ApproovService.setServiceMutator(mutator);
        ApproovService.setOkHttpClientBuilder((builder != null) ? builder : fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        if (fixture != null)
            fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    private Request request(String path) {
        return new Request.Builder().url(fixture.protectedServer.url(path)).build();
    }

    private RecordedRequest take() throws Exception {
        RecordedRequest recorded = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the request was not delivered", recorded);
        return recorded;
    }

    private static void assertRenamed(String what, RecordedRequest recorded) {
        assertNull(what + ": no default token header", recorded.getHeader("Approov-Token"));
        assertEquals(what + ": one token, under the renamed header", 1, recorded.getHeaders().values(RENAMED).size());
        assertEquals(what + ": a token", 3, recorded.getHeader(RENAMED).split("\\.").length);
    }

    @Test
    public void aPlainRequestIsProcessedOnce() throws Exception {
        RenamingMutator mutator = new RenamingMutator();
        start(mutator, null);
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/get")).execute()) {
            assertEquals(200, response.code());
        }
        assertRenamed("GET", take());
        assertEquals("GET: the hook runs once", 1, mutator.processed.get());

        Request post = request("/post").newBuilder()
                .post(RequestBody.create("{}", MediaType.parse("application/json"))).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(post).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = take();
        assertEquals("POST", recorded.getMethod());
        assertRenamed("POST", recorded);
        assertEquals("POST: the hook runs once", 2, mutator.processed.get());
    }

    @Test
    public void aSameOriginRedirectIsProcessedAgain() throws Exception {
        RenamingMutator mutator = new RenamingMutator();
        start(mutator, null);
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        assertRenamed("first attempt", take());
        RecordedRequest redirect = take();
        assertEquals("/next", redirect.getPath());
        assertRenamed("redirect", redirect);
        assertEquals("the hook runs for each attempt", 2, mutator.processed.get());
    }

    @Test
    public void anAuthenticatorRetryIsProcessedAgain() throws Exception {
        RenamingMutator mutator = new RenamingMutator();
        start(mutator, null);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().authenticator((route, response) -> {
            if ("Bearer second".equals(response.request().header("Authorization")))
                return null;
            return response.request().newBuilder().header("Authorization", "Bearer second").build();
        }));
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(401));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/auth")).execute()) {
            assertEquals(200, response.code());
        }
        assertRenamed("first attempt", take());
        RecordedRequest retry = take();
        assertEquals("Bearer second", retry.getHeader("Authorization"));
        assertRenamed("retry", retry);
        assertEquals("the hook runs for each attempt", 2, mutator.processed.get());
    }

    @Test
    public void aUrlChangedAfterTheApproovInterceptorIsProcessedAgain() throws Exception {
        RenamingMutator mutator = new RenamingMutator();
        start(mutator, null);
        Interceptor move = chain -> chain.proceed(chain.request().newBuilder()
                .url(chain.request().url().newBuilder().encodedPath("/moved").build()).build());
        OkHttpClient client = ApproovService.getOkHttpClient().newBuilder().addInterceptor(move).build();
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = take();
        assertEquals("/moved", recorded.getPath());
        assertRenamed("moved request", recorded);
        assertEquals("the hook runs for the request and again for the moved attempt", 2,
                mutator.processed.get());
    }

    @Test
    public void aStaleRequestIsSentUnchangedByAMutatorThatDoesNotSupportARefresh() throws Exception {
        RenamingMutator mutator = new RenamingMutator();
        AtomicInteger attempts = new AtomicInteger();
        Interceptor hold = chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
        start(mutator, null);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(hold));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/held")).execute()) {
            assertEquals(200, response.code());
        }
        assertRenamed("held request", take());
        assertEquals("a stale refresh is not made, so the hook runs once", 1, mutator.processed.get());
    }

    @Test
    public void aCombinedSignerDoesNotSendTheFirstPassTokenAgainOnAStaleRefresh() throws Exception {
        RenamingMutator decisions = new RenamingMutator();
        AtomicInteger attempts = new AtomicInteger();
        Interceptor hold = chain -> {
            if (attempts.getAndIncrement() == 0)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10));
            return chain.proceed(chain.request());
        };
        start(ApproovDefaultMessageSigning.combined(decisions), null);
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder().addNetworkInterceptor(hold));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/held")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = take();
        assertEquals("the decisions do not support a refresh, so their hook runs once", 1,
                decisions.processed.get());
        assertNull("the renamed header held the first-pass token, so the refresh does not restore it",
                recorded.getHeader(RENAMED));
        assertEquals("the refresh carries one token, the fresh one", 1,
                recorded.getHeaders().values("Approov-Token").size());
        String input = recorded.getHeader("Signature-Input");
        assertNotNull("the refreshed request is signed", input);
        assertTrue("the signature covers the token the request carries: " + input,
                input.contains("\"approov-token\""));
    }

    @Test
    public void aCombinedSignerRenamesAndSignsASameOriginRedirect() throws Exception {
        RenamingMutator decisions = new RenamingMutator();
        start(ApproovDefaultMessageSigning.combined(decisions), null);
        fixture.protectedServer.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/next"));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        try (Response response = ApproovService.getOkHttpClient().newCall(request("/start")).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = take();
        RecordedRequest redirect = take();
        assertEquals("/next", redirect.getPath());
        assertRenamed("first attempt", first);
        assertRenamed("redirect", redirect);
        assertEquals("the decisions run for each attempt", 2, decisions.processed.get());
        for (RecordedRequest recorded : new RecordedRequest[] {first, redirect}) {
            String input = recorded.getHeader("Signature-Input");
            String signature = recorded.getHeader("Signature");
            assertNotNull(recorded.getPath() + ": signed", signature);
            assertEquals(recorded.getPath() + ": one Signature header", Collections.singletonList(signature),
                    recorded.getHeaders().values("Signature"));
            assertTrue(recorded.getPath() + ": the renamed token header is covered: " + input,
                    input.contains("\"attestation\""));
            assertFalse(recorded.getPath() + ": the default token header is not covered: " + input,
                    input.contains("\"approov-token\""));
        }
    }
}
