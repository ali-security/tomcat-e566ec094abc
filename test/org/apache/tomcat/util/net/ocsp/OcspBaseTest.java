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
package org.apache.tomcat.util.net.ocsp;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileLock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import jakarta.servlet.http.HttpServletResponse;

import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.startup.TomcatBaseTest;
import org.apache.tomcat.jni.Library;
import org.apache.tomcat.util.buf.ByteChunk;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.TesterSupport;
import org.apache.tomcat.util.net.TesterSupport.SimpleServlet;
import org.apache.tomcat.util.net.openssl.OpenSSLStatus;

public class OcspBaseTest extends TomcatBaseTest {

    private static final File lockFile = new File("test/org/apache/tomcat/util/net/ocsp/ocsp-responder.lock");
    private static FileLock lock = null;

    @BeforeClass
    public static void obtainOcspResponderLock() throws IOException {
        @SuppressWarnings("resource")
        FileOutputStream fos = new FileOutputStream(lockFile);
        lock = fos.getChannel().lock();
    }

    @AfterClass
    public static void releaseOcspResponderLock() throws IOException {
        // Should not be null be in case obtaining the lock fails, avoid a second error.
        if (lock != null) {
            lock.release();
        }
    }


    @Parameters(name = "{0} with OpenSSL trust {2}")
    public static Collection<Object[]> parameters() {
        List<Object[]> parameterSets = new ArrayList<>();
        parameterSets.add(new Object[] { "JSSE", Boolean.FALSE, Boolean.FALSE,
                "org.apache.tomcat.util.net.jsse.JSSEImplementation"});
        parameterSets.add(new Object[] { "OpenSSL", Boolean.TRUE, Boolean.TRUE,
                "org.apache.tomcat.util.net.openssl.OpenSSLImplementation" });
        parameterSets.add(new Object[] { "OpenSSL", Boolean.TRUE, Boolean.FALSE,
                "org.apache.tomcat.util.net.openssl.OpenSSLImplementation" });
        parameterSets.add(new Object[] { "OpenSSL-FFM", Boolean.TRUE, Boolean.TRUE,
                "org.apache.tomcat.util.net.openssl.panama.OpenSSLImplementation" });
        parameterSets.add(new Object[] { "OpenSSL-FFM", Boolean.TRUE, Boolean.FALSE,
                "org.apache.tomcat.util.net.openssl.panama.OpenSSLImplementation" });

        return parameterSets;
    }

    @Parameter(0)
    public String connectorName;

    @Parameter(1)
    public boolean useOpenSSL;

    @Parameter(2)
    public boolean useOpenSSLTrust;

    @Parameter(3)
    public String sslImplementationName;

    @Override
    public void setUp() throws Exception {
        super.setUp();
        Tomcat tomcat = getTomcatInstance();
        TesterSupport.configureSSLImplementation(tomcat, sslImplementationName, useOpenSSL);
    }


    /*
     * The test certificates list two OCSP URLs in their Authority Information Access extension. The OpenSSL FFM
     * (panama) OpenSSLEngine in this version only parses an extension holding a single OCSP URL (multiple URL support
     * was added upstream in 23b9f256) so, with OpenSSL trust, it logs a parse error and never queries the OCSP
     * responder. Tests that require the handshake to fail because the OCSP check failed therefore cannot pass for that
     * configuration and are skipped. The OpenSSL FFM implementation is not included in tomcat-embed-core.
     */
    protected void assumeOcspFailureDetectable() {
        Assume.assumeFalse("OpenSSL FFM cannot parse the multiple OCSP URLs in the test certificates",
                "OpenSSL-FFM".equals(connectorName) && useOpenSSLTrust);
    }


    /*
     * Tests that expect the handshake to fail should override this method.
     */
    protected boolean isHandshakeFailureExpected() {
        return false;
    }


    /*
     * The test certificates list two OCSP URLs in their Authority Information Access extension. Tomcat Native prior to
     * 2.0.14 cannot handle OCSP requests with multiple responder URIs so, with OpenSSL trust, the OCSP check of the
     * client certificate always fails (even when soft fail is enabled) and handshakes that are expected to succeed fail.
     * With Tomcat Native 2.0.12 the server drops the connection and the client sees
     * "java.net.SocketException: Unexpected end of file from server". Those tests are skipped for older Tomcat Native
     * versions. The Tomcat Native version is only known once Tomcat has been started.
     */
    private void assumeTcnativeOcspUrlsSupported(ClientCertificateVerification verifyClientCert, Boolean softFail) {
        if ("OpenSSL".equals(connectorName) && useOpenSSLTrust &&
                verifyClientCert == ClientCertificateVerification.ENABLED && !Boolean.FALSE.equals(softFail) &&
                !isHandshakeFailureExpected()) {
            int tcnVersion = Library.TCN_MAJOR_VERSION * 1000000 + Library.TCN_MINOR_VERSION * 1000 +
                    Library.TCN_PATCH_VERSION;
            Assume.assumeFalse(
                    "Tomcat Native " + Library.TCN_MAJOR_VERSION + "." + Library.TCN_MINOR_VERSION + "." +
                            Library.TCN_PATCH_VERSION + " cannot handle the multiple OCSP URLs in the test certificates",
                    tcnVersion < 2000014);
        }
    }


    protected void doTest(boolean clientCertValid, boolean serverCertValid, ClientCertificateVerification verifyClientCert,
            boolean verifyServerCert) throws Exception {
        doTest(clientCertValid, serverCertValid, verifyClientCert, verifyServerCert, null);
    }


    protected void doTest(boolean clientCertValid, boolean serverCertValid, ClientCertificateVerification verifyClientCert,
            boolean verifyServerCert, Boolean softFail) throws Exception {

        if ("OpenSSL-FFM".equals(connectorName)) {
            Assume.assumeFalse(OpenSSLStatus.isBoringSSL() || OpenSSLStatus.isLibreSSLPre35());
        }
        Assume.assumeFalse(!useOpenSSLTrust && verifyClientCert == ClientCertificateVerification.OPTIONAL_NO_CA);

        Tomcat tomcat = getTomcatInstance();

        // No file system docBase required
        Context ctx = tomcat.addContext("", null);

        Tomcat.addServlet(ctx, "simple", new SimpleServlet());
        ctx.addServletMappingDecoded("/simple", "simple");

        if (serverCertValid) {
            TesterSupport.initSsl(tomcat, useOpenSSLTrust);
        } else {
            TesterSupport.initSsl(tomcat, TesterSupport.LOCALHOST_CRL_RSA_JKS, useOpenSSLTrust);
        }
        SSLHostConfig sslHostConfig = tomcat.getConnector().findSslHostConfigs()[0];
        switch (verifyClientCert) {
            case DEFAULT:
                sslHostConfig.setCertificateVerification("required");
                break;
            case DISABLED:
                sslHostConfig.setOcspEnabled(false);
                sslHostConfig.setCertificateVerification("required");
                break;
            case ENABLED:
                sslHostConfig.setOcspEnabled(true);
                sslHostConfig.setCertificateVerification("required");
                break;
            case OPTIONAL_NO_CA:
                sslHostConfig.setOcspEnabled(true);
                sslHostConfig.setCertificateVerification("optionalNoCA");
                break;

        }

        if (clientCertValid) {
            TesterSupport.configureClientSsl(verifyServerCert, TesterSupport.CLIENT_JKS);
        } else {
            TesterSupport.configureClientSsl(verifyServerCert, TesterSupport.CLIENT_CRL_JKS);
        }

        if (softFail != null) {
            sslHostConfig.setOcspSoftFail(softFail.booleanValue());
        }

        /*
         * Use shorter timeout to speed up test.
         *
         * Note: JSSE timeout set earlier as it requires setting a system property that is read once in a static
         * initializer.
         */
        if (useOpenSSLTrust) {
            sslHostConfig.setOcspTimeout(1000);
        }

        tomcat.start();

        assumeTcnativeOcspUrlsSupported(verifyClientCert, softFail);

        int rc = getUrl("https://localhost:" + getPort() + "/simple", new ByteChunk(), false);

        // If the TLS handshake fails, the test won't get this far.
        Assert.assertEquals(HttpServletResponse.SC_OK, rc);
    }


    protected enum ClientCertificateVerification {
        DEFAULT,
        ENABLED,
        OPTIONAL_NO_CA,
        DISABLED
    }

}
