/*
 Licensed to Diennea S.r.l. under one
 or more contributor license agreements. See the NOTICE file
 distributed with this work for additional information
 regarding copyright ownership. Diennea S.r.l. licenses this file
 to you under the Apache License, Version 2.0 (the
 "License"); you may not use this file except in compliance
 with the License.  You may obtain a copy of the License at

 http://www.apache.org/licenses/LICENSE-2.0

 Unless required by applicable law or agreed to in writing,
 software distributed under the License is distributed on an
 "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 KIND, either express or implied.  See the License for the
 specific language governing permissions and limitations
 under the License.

 */
package org.carapaceproxy.server.mapper;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.hamcrest.CoreMatchers.allOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.util.Map;
import org.carapaceproxy.core.EndpointKey;
import org.carapaceproxy.core.RuntimeServerConfiguration;
import org.carapaceproxy.server.backends.BackendHealthCheck;
import org.carapaceproxy.server.backends.BackendHealthManager;
import org.carapaceproxy.server.backends.BackendHealthStatus;
import org.carapaceproxy.server.config.BackendConfiguration;
import org.carapaceproxy.utils.TestEndpointMapper;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 *
 * @author francesco.caliumi
 */
public class HealthCheckIT {

    @RegisterExtension
    public WireMockExtension wireMockRule = WireMockExtension.newInstance().failOnUnmatchedRequests(true).configureStaticDsl(true).options(WireMockConfiguration.options().port(0)).build();

    @TempDir
    public File tmpDir;

    @Test
    public void test() throws Exception {
        final BackendConfiguration b1conf = new BackendConfiguration("myid", "localhost", wireMockRule.getPort(), "/status.html", -1);
        final EndpointMapper mapper = new TestEndpointMapper(b1conf, false);
        final RuntimeServerConfiguration conf = new RuntimeServerConfiguration();
        final BackendHealthManager hman = new BackendHealthManager(conf, mapper);
        {
            // Backend returns 200 OK, making it available.
            stubFor(get(urlEqualTo("/status.html"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withBody("Ok..."))
            );

            final long startTs = System.currentTimeMillis();
            hman.run();
            final long endTs = System.currentTimeMillis();

            final Map<EndpointKey, BackendHealthStatus> status = hman.getBackendsSnapshot();
            System.out.println("status=" + status);
            assertThat(status.size(), is(1));

            final BackendConfiguration bconf = mapper.getBackends().get(b1conf.id());
            assertThat(bconf.id(), is("myid"));
            assertThat(bconf.host(), is("localhost"));
            assertThat(bconf.port(), is(wireMockRule.getPort()));
            assertThat(bconf.probePath(), is("/status.html"));

            final BackendHealthStatus _status = status.get(b1conf.hostPort());
            assertThat(_status, is(not(nullValue())));
            assertThat(_status.getHostPort(), is(b1conf.hostPort()));
            assertThat(_status.getStatus(), is(BackendHealthStatus.Status.COLD));
            assertThat(_status.getUnreachableSince(), is(0L));
            assertThat(_status.getLastUnreachable(), lessThan(_status.getLastReachable()));
            assertThat(_status.getLastReachable(), allOf(greaterThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));

            final BackendHealthCheck lastProbe = _status.getLastProbe();
            assertThat(lastProbe, is(not(nullValue())));
            assertThat(lastProbe.path(), is("/status.html"));
            assertThat(lastProbe.endTs() >= startTs, is(true));
            assertThat(lastProbe.endTs() <= endTs, is(true));
            assertThat(lastProbe.ok(), is(true));
            assertThat(lastProbe.httpResponse(), is("200 OK"));
            assertThat(lastProbe.httpBody(), is("Ok..."));
        }
        {
            // Backend returns 500, marking it unavailable.
            stubFor(get(urlEqualTo("/status.html"))
                    .willReturn(aResponse()
                            .withStatus(500)
                            .withBody("ERROR"))
            );

            final long startTs = System.currentTimeMillis();
            hman.run();
            final long endTs = System.currentTimeMillis();

            final Map<EndpointKey, BackendHealthStatus> status = hman.getBackendsSnapshot();
            System.out.println("status=" + status);
            assertThat(status.size(), is(1));

            final BackendConfiguration bconf = mapper.getBackends().get(b1conf.id());
            assertThat(bconf.id(), is("myid"));
            assertThat(bconf.host(), is("localhost"));
            assertThat(bconf.port(), is(wireMockRule.getPort()));
            assertThat(bconf.probePath(), is("/status.html"));

            final BackendHealthStatus _status = status.get(b1conf.hostPort());
            assertThat(_status, is(not(nullValue())));
            assertThat(_status.getHostPort(), is(b1conf.hostPort()));
            assertThat(_status.getStatus(), is(BackendHealthStatus.Status.DOWN));
            assertThat(_status.getLastReachable(), allOf(lessThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));
            assertThat(_status.getUnreachableSince(), allOf(greaterThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));
            assertThat(_status.getLastUnreachable(), is(_status.getUnreachableSince()));

            final BackendHealthCheck lastProbe = _status.getLastProbe();
            assertThat(lastProbe, is(not(nullValue())));
            assertThat(lastProbe.path(), is("/status.html"));
            assertThat(lastProbe.endTs() >= startTs, is(true));
            assertThat(lastProbe.endTs() <= endTs, is(true));
            assertThat(lastProbe.ok(), is(false));
            System.out.println("HTTP MESSAGE: " + lastProbe.httpResponse());
            System.out.println("STATUS INFO: " + lastProbe.httpBody());
            assertThat(lastProbe.httpResponse(), is("500 Server Error"));
            assertThat(lastProbe.httpBody(), is("ERROR"));
        }
        {
            // Backend remains in error, keeping it unreachable.
            stubFor(get(urlEqualTo("/status.html"))
                    .willReturn(aResponse()
                            .withStatus(500)
                            .withBody("ERROR"))
            );

            final long startTs = System.currentTimeMillis();
            hman.run();
            final long endTs = System.currentTimeMillis();

            final Map<EndpointKey, BackendHealthStatus> status = hman.getBackendsSnapshot();
            System.out.println("status=" + status);
            assertThat(status.size(), is(1));

            final BackendConfiguration bconf = mapper.getBackends().get(b1conf.id());
            assertThat(bconf.id(), is("myid"));
            assertThat(bconf.host(), is("localhost"));
            assertThat(bconf.port(), is(wireMockRule.getPort()));
            assertThat(bconf.probePath(), is("/status.html"));

            final BackendHealthStatus _status = status.get(b1conf.hostPort());
            assertThat(_status, is(not(nullValue())));
            assertThat(_status.getHostPort(), is(b1conf.hostPort()));
            assertThat(_status.getStatus(), is(BackendHealthStatus.Status.DOWN));
            assertThat(_status.getLastReachable(), allOf(lessThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));
            assertThat(_status.getUnreachableSince(), allOf(lessThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));
            assertThat(_status.getLastUnreachable(), allOf(greaterThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));

            final BackendHealthCheck lastProbe = _status.getLastProbe();
            assertThat(lastProbe, is(not(nullValue())));
            assertThat(lastProbe.path(), is("/status.html"));
            assertThat(lastProbe.endTs() >= startTs, is(true));
            assertThat(lastProbe.endTs() <= endTs, is(true));
            assertThat(lastProbe.ok(), is(false));
            System.out.println("HTTP MESSAGE: " + lastProbe.httpResponse());
            System.out.println("STATUS INFO: " + lastProbe.httpBody());
            assertThat(lastProbe.httpResponse(), is("500 Server Error"));
            assertThat(lastProbe.httpBody(), is("ERROR"));
        }
        {
            // Backend recovers and returns 201, marking it available again.
            stubFor(get(urlEqualTo("/status.html"))
                    .willReturn(aResponse()
                            .withStatus(201)
                            .withBody("Ok..."))
            );

            final long startTs = System.currentTimeMillis();
            hman.run();
            final long endTs = System.currentTimeMillis();

            final Map<EndpointKey, BackendHealthStatus> status = hman.getBackendsSnapshot();
            System.out.println("status=" + status);
            assertThat(status.size(), is(1));

            final BackendConfiguration bconf = mapper.getBackends().get(b1conf.id());
            assertThat(bconf.id(), is("myid"));
            assertThat(bconf.host(), is("localhost"));
            assertThat(bconf.port(), is(wireMockRule.getPort()));
            assertThat(bconf.probePath(), is("/status.html"));

            final BackendHealthStatus _status = status.get(b1conf.hostPort());
            assertThat(_status, is(not(nullValue())));
            assertThat(_status.getHostPort(), is(b1conf.hostPort()));
            assertThat(_status.getStatus(), is(BackendHealthStatus.Status.COLD));
            assertThat(_status.getUnreachableSince(), is(0L));
            assertThat(_status.getLastUnreachable(), allOf(lessThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));
            assertThat(_status.getLastReachable(), allOf(greaterThanOrEqualTo(startTs), lessThanOrEqualTo(endTs)));

            final BackendHealthCheck lastProbe = _status.getLastProbe();
            assertThat(lastProbe, is(not(nullValue())));
            assertThat(lastProbe.path(), is("/status.html"));
            assertThat(lastProbe.endTs() >= startTs, is(true));
            assertThat(lastProbe.endTs() <= endTs, is(true));
            assertThat(lastProbe.ok(), is(true));
            System.out.println("HTTP MESSAGE: " + lastProbe.httpResponse());
            System.out.println("STATUS INFO: " + lastProbe.httpBody());
            assertThat(lastProbe.httpResponse(), is("201 Created"));
            assertThat(lastProbe.httpBody(), is("Ok..."));
        }
    }
}
