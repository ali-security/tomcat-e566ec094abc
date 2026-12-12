/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.catalina.valves;

import java.io.CharArrayWriter;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.tomcat.util.http.Method;
import org.apache.tomcat.util.json.JSONParser;

/**
 * The access log elements that write the request line (<code>%r</code>), the request URI (<code>%U</code>) and the
 * query string (<code>%q</code>) obtain their values directly from the request. Requests that are rejected during
 * validation are still written to the access log, so those values may contain characters - such as quotes, control
 * characters and non-ASCII characters - that would otherwise corrupt the access log or allow additional log entries to
 * be forged. These tests confirm that those elements escape the values they write.
 */
public class TestAbstractAccessLogValveElementEscape {

    /*
     * A request URI containing characters that have to be escaped before they are written to the access log.
     */
    private static final String REQUEST_URI = "/app/\"quoted\"\\path\u00e4";
    private static final String REQUEST_URI_ESCAPED = "/app/\\\"quoted\\\"\\\\path\\u00e4";

    /*
     * A query string that tries to terminate the current access log entry and inject an additional, forged one.
     */
    private static final String QUERY =
            "a=1\r\n127.0.0.1 - - [01/Jan/2026:00:00:00 +0000] \"GET /forged HTTP/1.1\" 200 0";
    private static final String QUERY_ESCAPED =
            "a=1\\r\\n127.0.0.1 - - [01/Jan/2026:00:00:00 +0000] \\\"GET /forged HTTP/1.1\\\" 200 0";


    @Test
    public void testRequestElementEscapesUriAndQuery() {
        String result = render(new AbstractAccessLogValve.RequestElement(), createRequest(REQUEST_URI, QUERY));
        Assert.assertEquals("GET " + REQUEST_URI_ESCAPED + "?" + QUERY_ESCAPED + " HTTP/1.1", result);
        assertNoInjection(result);
    }


    @Test
    public void testRequestElementWithoutQuery() {
        Assert.assertEquals("GET /app HTTP/1.1",
                render(new AbstractAccessLogValve.RequestElement(), createRequest("/app", null)));
    }


    @Test
    public void testRequestElementWithEmptyQuery() {
        // An empty query string must not be written as "-"
        Assert.assertEquals("GET /app? HTTP/1.1",
                render(new AbstractAccessLogValve.RequestElement(), createRequest("/app", "")));
    }


    @Test
    public void testRequestURIElementEscapesUri() {
        String result = render(new AbstractAccessLogValve.RequestURIElement(), createRequest(REQUEST_URI, QUERY));
        Assert.assertEquals(REQUEST_URI_ESCAPED, result);
        assertNoInjection(result);
    }


    @Test
    public void testRequestURIElementWithoutRequest() {
        Assert.assertEquals("-", render(new AbstractAccessLogValve.RequestURIElement(), null));
    }


    @Test
    public void testQueryElementEscapesQuery() {
        String result = render(new AbstractAccessLogValve.QueryElement(), createRequest(REQUEST_URI, QUERY));
        Assert.assertEquals("?" + QUERY_ESCAPED, result);
        assertNoInjection(result);
    }


    @Test
    public void testQueryElementWithoutQuery() {
        Assert.assertEquals("", render(new AbstractAccessLogValve.QueryElement(), createRequest("/app", null)));
    }


    @Test
    public void testQueryElementWithEmptyQuery() {
        // An empty query string must not be written as "-"
        Assert.assertEquals("?", render(new AbstractAccessLogValve.QueryElement(), createRequest("/app", "")));
    }


    /*
     * With non-default relaxedPathChars / relaxedQueryChars a quote may appear in the request URI and the query
     * string. Unless those values are escaped, they can be used to inject arbitrary JSON into the JSON access log.
     */
    @Test
    public void testJsonAccessLogNoInjection() throws Exception {
        JsonAccessLogValve valve = new JsonAccessLogValve();
        valve.setPattern("%r %U %q");

        Request request = createRequest("/app/\",\"forgedUri\":\"x", "a=1\",\"forgedQuery\":\"x");
        CharArrayWriter buf = new CharArrayWriter();
        for (AbstractAccessLogValve.AccessLogElement element : valve.logElements) {
            element.addElement(buf, request, null, 0);
        }
        String result = buf.toString();

        // The parser returns string values as they appear in the log, i.e. still escaped
        Map<String,Object> json = new JSONParser(result).object();
        Assert.assertEquals(result, 3, json.size());
        Assert.assertFalse(result, json.containsKey("forgedUri"));
        Assert.assertFalse(result, json.containsKey("forgedQuery"));
        Assert.assertEquals("GET /app/\\\",\\\"forgedUri\\\":\\\"x?a=1\\\",\\\"forgedQuery\\\":\\\"x HTTP/1.1",
                json.get("request"));
        Assert.assertEquals("/app/\\\",\\\"forgedUri\\\":\\\"x", json.get("path"));
        Assert.assertEquals("?a=1\\\",\\\"forgedQuery\\\":\\\"x", json.get("query"));
    }


    private static void assertNoInjection(String result) {
        // A new log entry must not be possible to inject
        Assert.assertEquals("Unescaped CR in [" + result + "]", -1, result.indexOf('\r'));
        Assert.assertEquals("Unescaped LF in [" + result + "]", -1, result.indexOf('\n'));
        // Every quote has to be escaped else a quoted field (such as "%r") can be terminated early
        Assert.assertEquals("Unescaped quote in [" + result + "]", -1, result.replace("\\\"", "").indexOf('\"'));
    }


    private static String render(AbstractAccessLogValve.AccessLogElement element, Request request) {
        CharArrayWriter buf = new CharArrayWriter();
        element.addElement(buf, request, null, 0);
        return buf.toString();
    }


    private static Request createRequest(String uri, String query) {
        org.apache.coyote.Request coyoteRequest = new org.apache.coyote.Request();
        coyoteRequest.method().setString(Method.GET);
        coyoteRequest.protocol().setString("HTTP/1.1");
        coyoteRequest.requestURI().setString(uri);
        coyoteRequest.queryString().setString(query);

        return new Request(new Connector(), coyoteRequest);
    }
}
