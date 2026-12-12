/*
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.coyote.http2;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.Adapter;
import org.apache.coyote.Request;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.coyote.http11.upgrade.InternalHttpUpgradeHandler;
import org.apache.tomcat.util.http.MimeHeaders;
import org.apache.tomcat.util.net.SocketWrapperBase;

/**
 * Tests that a stream that is replaced by the container thread after the stream has been looked up for a new header
 * block, but before the headers in that block have been decoded, does not receive those headers.
 */
public class TestHttp2HeadersStartStreamReplacement extends Http2TestBase {

    private static final String INJECTED_VALUE = "injected";


    @Test
    public void testTrailerHeadersAfterStreamReplacedDuringHeadersStart() throws Exception {
        http2Connect();

        ReplacingHttp2Protocol replacingProtocol = (ReplacingHttp2Protocol) http2Protocol;

        ((AbstractHttp11Protocol<?>) http2Protocol.getHttp11Protocol()).setAllowedTrailerHeaders(TRAILER_HEADER_NAME);

        // POST request on stream 3 with no end of stream so trailer headers can follow
        byte[] headersFrameHeader = new byte[9];
        ByteBuffer headersPayload = ByteBuffer.allocate(128);
        byte[] dataFrameHeader = new byte[9];
        ByteBuffer dataPayload = ByteBuffer.allocate(128);
        buildPostRequest(headersFrameHeader, headersPayload, false, dataFrameHeader, dataPayload, null, true, 3);
        writeFrame(headersFrameHeader, headersPayload);

        // Stream 3 must still be active (servlet processing it) when the trailer field block starts
        Assert.assertTrue(replacingProtocol.servletStarted.await(10, TimeUnit.SECONDS));

        // Complete trailer field block for stream 3
        byte[] trailerFrameHeader = new byte[9];
        ByteBuffer trailerPayload = ByteBuffer.allocate(128);
        MimeHeaders trailers = new MimeHeaders();
        trailers.addValue(TRAILER_HEADER_NAME).setString(INJECTED_VALUE);
        hpackEncoder.encode(trailers, trailerPayload);
        trailerPayload.flip();
        ByteUtil.setThreeBytes(trailerFrameHeader, 0, trailerPayload.limit());
        trailerFrameHeader[3] = FrameType.HEADERS.getIdByte();
        // Flags. end of stream (0x01) and end of headers (0x04)
        trailerFrameHeader[4] = 0x05;
        ByteUtil.set31Bits(trailerFrameHeader, 5, 3);
        writeFrame(trailerFrameHeader, trailerPayload);

        Assert.assertTrue(replacingProtocol.trailerBlockProcessed.await(10, TimeUnit.SECONDS));
        Assert.assertTrue(replacingProtocol.streamReplaced.get());
        // The trailer field must not be passed to the replaced stream
        Assert.assertFalse(replacingProtocol.trailerPassedToReplacedStream.get());

        // Let the servlet processing the replaced stream complete
        replacingProtocol.servletRelease.countDown();

        // The connection must remain usable
        byte[] frameHeader = new byte[9];
        ByteBuffer getPayload = ByteBuffer.allocate(128);
        buildGetRequest(frameHeader, getPayload, null, 5, "/simple");
        writeFrame(frameHeader, getPayload);

        int frames = 0;
        while (!output.getTrace().contains("5-EndOfStream") && frames < 20) {
            parser.readFrame();
            frames++;
        }

        String trace = output.getTrace();
        Assert.assertTrue(trace, trace.contains("5-EndOfStream"));
        Assert.assertFalse(replacingProtocol.trailerPassedToReplacedStream.get());
    }


    @Override
    protected void enableHttp2(long maxConcurrentStreams, boolean tls, long readTimeout, long writeTimeout,
            long keepAliveTimeout, long streamReadTimout, long streamWriteTimeout) {
        Tomcat tomcat = getTomcatInstance();
        Connector connector = tomcat.getConnector();
        Assert.assertTrue(connector.setProperty("useAsyncIO", Boolean.toString(useAsyncIO)));
        http2Protocol = new ReplacingHttp2Protocol();
        http2Protocol.setReadTimeout(readTimeout);
        http2Protocol.setWriteTimeout(writeTimeout);
        http2Protocol.setKeepAliveTimeout(keepAliveTimeout);
        http2Protocol.setStreamReadTimeout(streamReadTimout);
        http2Protocol.setStreamWriteTimeout(streamWriteTimeout);
        http2Protocol.setMaxConcurrentStreams(maxConcurrentStreams);
        http2Protocol.setHttp11Protocol((AbstractHttp11Protocol<?>) connector.getProtocolHandler());
        connector.addUpgradeProtocol(http2Protocol);
    }


    @Override
    protected void configureAndStartWebApplication() throws LifecycleException {
        Tomcat tomcat = getTomcatInstance();

        // Retain '/simple' url-pattern since it enables code re-use
        Context ctxt = getProgrammaticRootContext();
        Tomcat.addServlet(ctxt, "blocking", new BlockingPostServlet((ReplacingHttp2Protocol) http2Protocol));
        ctxt.addServletMappingDecoded("/simple", "blocking");

        tomcat.start();
    }


    private static class ReplacingHttp2Protocol extends Http2Protocol {

        private final CountDownLatch servletStarted = new CountDownLatch(1);
        private final CountDownLatch servletRelease = new CountDownLatch(1);
        private final CountDownLatch trailerBlockProcessed = new CountDownLatch(1);
        private final AtomicBoolean streamReplaced = new AtomicBoolean(false);
        private final AtomicBoolean trailerPassedToReplacedStream = new AtomicBoolean(false);

        @Override
        public String getHttpUpgradeName(boolean isSSLEnabled) {
            return "h2c";
        }

        @Override
        public InternalHttpUpgradeHandler getInternalUpgradeHandler(SocketWrapperBase<?> socketWrapper,
                Adapter adapter, Request coyoteRequest) {
            return socketWrapper.hasAsyncIO() ?
                    new ReplacingHttp2AsyncUpgradeHandler(this, adapter, coyoteRequest, socketWrapper) :
                    new ReplacingHttp2UpgradeHandler(this, adapter, coyoteRequest, socketWrapper);
        }

        @Override
        boolean isTrailerHeaderAllowed(String headerName) {
            if (streamReplaced.get() && TRAILER_HEADER_NAME.equals(headerName)) {
                trailerPassedToReplacedStream.set(true);
            }
            return super.isTrailerHeaderAllowed(headerName);
        }

        void afterHeadersStart(Http2UpgradeHandler handler, int streamId, boolean headersEndStream) {
            // Only the trailer field block for stream 3 has the end of stream flag set
            if (streamId == 3 && headersEndStream && !streamReplaced.get()) {
                Stream stream = handler.getStream(streamId);
                if (stream != null) {
                    /*
                     * Simulate the container thread replacing the stream after the stream has been looked up for the
                     * trailer field block but before any of the trailer fields have been decoded.
                     */
                    stream.replace();
                    streamReplaced.set(true);
                }
            }
        }

        void afterHeadersEnd(int streamId) {
            if (streamId == 3 && streamReplaced.get()) {
                trailerBlockProcessed.countDown();
            }
        }
    }


    private static class ReplacingHttp2UpgradeHandler extends Http2UpgradeHandler {

        private final ReplacingHttp2Protocol replacingProtocol;

        ReplacingHttp2UpgradeHandler(ReplacingHttp2Protocol protocol, Adapter adapter, Request coyoteRequest,
                SocketWrapperBase<?> socketWrapper) {
            super(protocol, adapter, coyoteRequest, socketWrapper);
            this.replacingProtocol = protocol;
        }

        @Override
        public void headersStart(int streamId, boolean headersEndStream) throws Http2Exception, IOException {
            super.headersStart(streamId, headersEndStream);
            replacingProtocol.afterHeadersStart(this, streamId, headersEndStream);
        }

        @Override
        public void headersEnd(int streamId, boolean endOfStream) throws Http2Exception {
            super.headersEnd(streamId, endOfStream);
            replacingProtocol.afterHeadersEnd(streamId);
        }
    }


    private static class ReplacingHttp2AsyncUpgradeHandler extends Http2AsyncUpgradeHandler {

        private final ReplacingHttp2Protocol replacingProtocol;

        ReplacingHttp2AsyncUpgradeHandler(ReplacingHttp2Protocol protocol, Adapter adapter, Request coyoteRequest,
                SocketWrapperBase<?> socketWrapper) {
            super(protocol, adapter, coyoteRequest, socketWrapper);
            this.replacingProtocol = protocol;
        }

        @Override
        public void headersStart(int streamId, boolean headersEndStream) throws Http2Exception, IOException {
            super.headersStart(streamId, headersEndStream);
            replacingProtocol.afterHeadersStart(this, streamId, headersEndStream);
        }

        @Override
        public void headersEnd(int streamId, boolean endOfStream) throws Http2Exception {
            super.headersEnd(streamId, endOfStream);
            replacingProtocol.afterHeadersEnd(streamId);
        }
    }


    private static class BlockingPostServlet extends SimpleServlet {

        private static final long serialVersionUID = 1L;

        private final transient ReplacingHttp2Protocol protocol;

        BlockingPostServlet(ReplacingHttp2Protocol protocol) {
            this.protocol = protocol;
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            // Keep the stream active until the trailer field block has been processed. Do not read the request body.
            protocol.servletStarted.countDown();
            try {
                protocol.servletRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new ServletException(e);
            }
            resp.setStatus(HttpServletResponse.SC_OK);
        }
    }
}
