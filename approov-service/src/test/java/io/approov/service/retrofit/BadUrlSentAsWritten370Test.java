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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.criticalblue.approovsdk.Approov;
import com.criticalblue.minisdk.testing.AttesterProxyController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * A cleartext request to an Approov API domain whose token fetch returns BAD_URL,
 * under a service mutator that lets it proceed, goes out exactly as the app wrote
 * it: no token header (empty or with the status), no trace header although the
 * SDK gives a trace ID, no secure string and no signature, also with message
 * signing installed. The request on the wire is compared with the same app
 * request sent by a plain OkHttp client.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class BadUrlSentAsWritten370Test {
    private static final String PLACEHOLDER = "api-key-placeholder";
    private static final String SECRET = "real-api-key-value";

    private TwoOriginFixture fixture;
    private MockWebServer cleartext;
    private RecordingSdk sdk;

    // a custom mutator that proceeds on every token fetch and accepts every substitution
    private final ApproovServiceMutator acceptEverything = new ApproovServiceMutator() {
        @Override
        public boolean handleInterceptorFetchTokenResult(Approov.TokenFetchResult approovResults, String url) {
            return true;
        }

        @Override
        public boolean handleInterceptorHeaderSubstitutionResult(Approov.TokenFetchResult approovResults,
                String header) {
            return true;
        }

        @Override
        public boolean handleInterceptorQueryParamSubstitutionResult(Approov.TokenFetchResult approovResults,
                String queryKey) {
            return true;
        }

        @Override
        public String toString() {
            return "accept everything";
        }
    };

    @Before
    public void setUp() throws Exception {
        // localhost is an Approov API domain; the cleartext server listens on it too
        fixture = new TwoOriginFixture(true, PLACEHOLDER, SECRET);
        cleartext = new MockWebServer();
        cleartext.start(InetAddress.getByName("localhost"), 0);
        ApproovService.reset();
        sdk = RecordingSdk.install();
        fixture.initialize();
        ApproovService.addSubstitutionHeader("Api-Key", null);
        ApproovService.addSubstitutionQueryParam("key");
        ApproovService.setOkHttpClientBuilder(fixture.trustingBuilder());
    }

    @After
    public void tearDown() throws Exception {
        cleartext.shutdown();
        fixture.shutdown();
        ApproovService.reset();
        RecordingSdk.uninstall();
    }

    // the app's request: a cleartext POST with a body and a placeholder in a header and in the query
    private Request appRequest() {
        HttpUrl url = cleartext.url("/data").newBuilder().addQueryParameter("key", PLACEHOLDER).build();
        return new Request.Builder().url(url)
                .header("Api-Key", PLACEHOLDER)
                .post(RequestBody.create("{\"a\":1}", MediaType.get("application/json")))
                .build();
    }

    private RecordedRequest sendAndTake(OkHttpClient client) throws Exception {
        cleartext.enqueue(new MockResponse().setBody("ok"));
        try (Response response = client.newCall(appRequest()).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest recorded = cleartext.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("not delivered", recorded);
        return recorded;
    }

    @Test
    public void aBadUrlRequestThatProceedsIsSentAsTheAppWroteIt() throws Exception {
        RecordedRequest expected = sendAndTake(new OkHttpClient());
        String expectedBody = expected.getBody().readUtf8();
        ApproovServiceMutator[] mutators = {ApproovServiceMutator.ALWAYS_PROCEED, TestSigning.alwaysProceed(),
            acceptEverything};
        for (ApproovServiceMutator mutator : mutators) {
            ApproovService.setServiceMutator(mutator);
            for (boolean useStatus : new boolean[] {false, true}) {
                ApproovService.setUseApproovStatusIfNoToken(useStatus);
                String what = mutator + (useStatus ? " (status in the token header)" : "");
                int tokenFetches = sdk.count("fetchApproovTokenAndWait");
                AttesterProxyController.setNextAttestationDirectiveJson("{\"operation\": \"fetchApproovToken\","
                        + " \"response\": {\"status\": \"BAD_URL\", \"traceID\": \"trace-BAD_URL\"}}");
                RecordedRequest recorded = sendAndTake(ApproovService.getOkHttpClient());
                assertEquals(what + ": the token was not fetched", tokenFetches + 1,
                        sdk.count("fetchApproovTokenAndWait"));
                assertEquals(what + ": request line", expected.getRequestLine(), recorded.getRequestLine());
                assertEquals(what + ": headers", expected.getHeaders().toMultimap(),
                        recorded.getHeaders().toMultimap());
                assertEquals(what + ": body", expectedBody, recorded.getBody().readUtf8());
            }
        }
        assertEquals("a secure string was fetched", 0, sdk.count("fetchSecureStringAndWait"));
    }

    // a mutator that makes the ALWAYS_PROCEED token decisions, does not support a refresh, and adds a header in
    // its processed request hook, counting the calls to it
    static final class ProceedingMutator implements ApproovServiceMutator {
        final AtomicInteger processed = new AtomicInteger();

        @Override
        public boolean handleInterceptorFetchTokenResult(Approov.TokenFetchResult approovResults, String url)
                throws ApproovException {
            return ApproovServiceMutator.ALWAYS_PROCEED.handleInterceptorFetchTokenResult(approovResults, url);
        }

        @Override
        public Request handleInterceptorProcessedRequest(Request request, ApproovRequestMutations changes) {
            processed.incrementAndGet();
            return request.newBuilder().header("Processed", "yes").build();
        }
    }

    @Test
    public void aRedirectFromCleartextToAnApproovHttpsOriginIsProtected() throws Exception {
        ProceedingMutator mutator = new ProceedingMutator();
        ApproovService.setServiceMutator(mutator);
        cleartext.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", fixture.protectedServer.url("/next").toString()));
        fixture.protectedServer.enqueue(new MockResponse().setBody("ok"));
        Request request = new Request.Builder().url(cleartext.url("/start")).build();
        try (Response response = ApproovService.getOkHttpClient().newCall(request).execute()) {
            assertEquals(200, response.code());
        }
        RecordedRequest first = cleartext.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest redirect = fixture.protectedServer.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("the cleartext request was not delivered", first);
        assertNotNull("the redirect was not delivered", redirect);
        LocalHttpsFixture.assertNoApproovHeaders(first);
        assertNull("the cleartext request was not processed", first.getHeader("Processed"));
        assertNotNull("the https redirect carries the token", redirect.getHeader("Approov-Token"));
        assertEquals("the https redirect is the first protection, so the hook runs for it", "yes",
                redirect.getHeader("Processed"));
        assertEquals("the processed request hook runs once", 1, mutator.processed.get());
    }
}
