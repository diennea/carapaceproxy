package org.carapaceproxy.core;

import static org.carapaceproxy.utils.AlpnUtils.configureAlpnForServer;
import static org.carapaceproxy.utils.CertificatesUtils.loadKeyStoreData;
import static org.carapaceproxy.utils.CertificatesUtils.loadKeyStoreFromFile;
import static org.carapaceproxy.utils.CertificatesUtils.readChainFromKeystore;
import com.google.common.hash.Hashing;
import io.netty.channel.Channel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.OpenSslCachingX509KeyManagerFactory;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.Attribute;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.DomainWildcardMappingBuilder;
import io.prometheus.client.Counter;
import java.io.File;
import java.io.IOException;
import java.net.IDN;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;
import javax.net.ssl.KeyManagerFactory;
import org.carapaceproxy.configstore.CertificateData;
import org.carapaceproxy.server.config.ConfigurationNotValidException;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.server.config.SSLCertificateConfiguration;
import org.carapaceproxy.utils.PrometheusUtils;
import org.carapaceproxy.utils.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.netty.DisposableServer;
import reactor.netty.FutureMono;

public class ListeningChannel {

    private static final Logger LOG = LoggerFactory.getLogger(ListeningChannel.class);

    private static final AttributeKey<Set<String>> CERTIFICATE_NAMES = AttributeKey.valueOf("certificate-names");

    private static final Counter TOTAL_REQUESTS_PER_LISTENER_COUNTER = PrometheusUtils.createCounter(
            "listeners", "requests_total", "total requests", "listener"
    ).register();

    private final int localPort;
    private final NetworkListenerConfiguration config;
    private final Counter.Child totalRequests;
    /**
     * SSL contexts this listener can present, keyed by certificate id.
     * <p>
     * Built from the <em>global</em> {@link RuntimeServerConfiguration#getCertificates()} map, so it is the
     * same set for every SSL listener: a listener serves the full certificate set and selects per connection
     * by SNI (see {@link #apply}). A {@link NetworkListenerConfiguration} carries no per-listener certificate
     * list — only a single {@link NetworkListenerConfiguration#defaultCertificate()} for clients that send no
     * SNI. Consequently there is no listener-specific certificate subset: when any certificate's binding
     * changes, every SSL listener must rebind.
     */
    private final Map<String, SslContext> sslContexts;
    /**
     * Digest of the keystore of each certificate, as it was when this listener was built.
     */
    private final Map<String, String> keystoreDigests;
    /**
     * Client connections accepted by this listener, closed when it is disposed.
     * It stays closed: a listener that stops late can still accept a connection after that.
     */
    private final ChannelGroup group = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true);
    private final File basePath;
    private final RuntimeServerConfiguration currentConfiguration;
    private final HttpProxyServer parent;
    private DisposableServer channel;

    public ListeningChannel(
            final File basePath,
            final RuntimeServerConfiguration currentConfiguration,
            final HttpProxyServer parent,
            final ConcurrentMap<String, SslContext> cachedSslContexts,
            final NetworkListenerConfiguration config,
            final Map<String, String> keystoreDigests
    ) throws ConfigurationNotValidException {
        this.localPort = config.port() + parent.getListenersOffsetPort();
        this.config = config;
        this.totalRequests = TOTAL_REQUESTS_PER_LISTENER_COUNTER.labels(config.host() + "_" + this.localPort);
        this.basePath = basePath;
        this.currentConfiguration = currentConfiguration;
        this.parent = parent;
        this.keystoreDigests = keystoreDigests;
        this.sslContexts = new HashMap<>(currentConfiguration.getCertificates().size());
        for (final SSLCertificateConfiguration certificate : currentConfiguration.getCertificates().values()) {
            final String certificateId = certificate.getId();
            final SslContext sslContext = cachedSslContexts.containsKey(certificateId)
                    ? cachedSslContexts.get(certificateId)
                    : bootSslContext(config, certificate);
            if (sslContext == null) {
                // certificate configuration has some problem, should fallback to default certificate (legacy behavior)
                continue;
            }
            sslContexts.put(certificateId, sslContext);
        }
    }

    private static KeyManagerFactory loadKeyFactory(final SSLCertificateConfiguration certificate, final KeyStore keystore) throws NoSuchAlgorithmException, KeyStoreException, UnrecoverableKeyException {
        final KeyManagerFactory keyFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        final KeyManagerFactory wrapperFactory = new OpenSslCachingX509KeyManagerFactory(keyFactory);
        wrapperFactory.init(keystore, certificate.getPassword().toCharArray());
        LOG.debug("Initialized KeyManagerFactory with algorithm: {}", wrapperFactory.getAlgorithm());
        return wrapperFactory;
    }

    public void disposeChannel() {
        // 2s timeouts: a longer wait can't drain HTTP/2 connections that the client keeps idle anyway,
        // and overlapping a 10s+ stall with a 30s certificate-rotation cycle stalls the reload pipeline.
        // Always attempt the event-loop group close in a finally so a disposeNow timeout doesn't leak it;
        // the group close itself can still throw IllegalStateException, callers must guard accordingly.
        try {
            this.channel.disposeNow(Duration.ofSeconds(2));
        } finally {
            FutureMono.from(this.group.close()).block(Duration.ofSeconds(2));
        }
    }

    public void incRequests() {
        totalRequests.inc();
    }

    void trackConnection(final Channel channel) {
        this.group.add(channel);
    }

    /**
     * Digests the keystore each certificate would be loaded from now, to compare it with {@link #getKeystoreDigests()}.
     *
     * @param configuration the configuration that lists the certificates
     * @param parent        the server, for the certificates kept in the store
     * @return a digest by certificate id; a certificate without data has no entry
     */
    static Map<String, String> keystoreDigests(final RuntimeServerConfiguration configuration, final HttpProxyServer parent) {
        final Map<String, String> digests = new HashMap<>();
        for (final SSLCertificateConfiguration certificate : configuration.getCertificates().values()) {
            // same order as loadKeyStore: the store first, then the file
            final CertificateData stored = parent.getDynamicCertificatesManager().getCertificateDataForDomain(certificate.getId());
            byte[] keystore = stored != null ? stored.getKeystoreData() : null;
            if ((keystore == null || keystore.length == 0) && !StringUtils.isBlank(certificate.getFile())) {
                final File file = certificate.getFile().startsWith("/") ? new File(certificate.getFile()) : new File(parent.getBasePath(), certificate.getFile());
                try {
                    keystore = Files.readAllBytes(file.toPath());
                } catch (final IOException e) {
                    // no listener can be built from it, so this never equals what a running listener remembers
                    digests.put(certificate.getId(), "unreadable");
                    continue;
                }
            }
            if (keystore != null && keystore.length > 0) {
                digests.put(certificate.getId(), Hashing.sha256().hashBytes(keystore).toString());
            }
        }
        return Map.copyOf(digests);
    }

    private SslContext bootSslContext(final NetworkListenerConfiguration listener, final SSLCertificateConfiguration certificate) throws ConfigurationNotValidException {
        try {
            final EndpointKey hostPort = new EndpointKey(listener.host(), listener.port()).offsetPort(parent.getListenersOffsetPort());
            final KeyStore keystore = loadKeyStore(certificate, hostPort);
            if (keystore == null) {
                // certificate configuration has some problem, should fallback to default certificate (legacy behavior)
                return null;
            }
            final KeyManagerFactory keyFactory = loadKeyFactory(certificate, keystore);
            final SslContextBuilder sslContextBuilder = SslContextBuilder
                    .forServer(keyFactory)
                    .enableOcsp(currentConfiguration.isOcspEnabled() && OpenSsl.isOcspSupported())
                    .trustManager(parent.getTrustStoreManager().getTrustManagerFactory())
                    .sslProvider(SslProvider.OPENSSL)
                    .protocols(listener.sslProtocols());

            configureAlpnForServer(sslContextBuilder, listener.protocols(), listener.host(), listener.port());

            final String sslCiphers = listener.sslCiphers();
            if (sslCiphers != null && !sslCiphers.isEmpty()) {
                LOG.debug("required sslCiphers {}", sslCiphers);
                final List<String> ciphers = Arrays.asList(sslCiphers.split(","));
                sslContextBuilder.ciphers(ciphers);
            }
            final SslContext sslContext = sslContextBuilder.build();
            final Certificate[] chain = readChainFromKeystore(keystore);
            sslContext.attributes().attr(CERTIFICATE_NAMES).set(chain.length > 0 ? dnsNames((X509Certificate) chain[0]) : Set.of());
            if (currentConfiguration.isOcspEnabled() && OpenSsl.isOcspSupported() && chain.length > 0) {
                parent.getOcspStaplingManager().addCertificateForStapling(chain);
                Attribute<Object> attr = sslContext.attributes().attr(AttributeKey.valueOf(Listeners.OCSP_CERTIFICATE_CHAIN));
                attr.set(chain[0]);
            }
            return sslContext;
        } catch (IOException | GeneralSecurityException err) {
            LOG.error("ERROR booting listener", err);
            throw new ConfigurationNotValidException(err);
        }
    }

    private KeyStore loadKeyStore(final SSLCertificateConfiguration certificate, final EndpointKey hostPort) throws KeyStoreException, NoSuchAlgorithmException, CertificateException, IOException {
        try {
            // Try to find certificate data on db
            final byte[] keystoreContent = parent.getDynamicCertificatesManager().getCertificateForDomain(certificate.getId());
            final KeyStore keystore;
            if (keystoreContent == null) {
                if (StringUtils.isBlank(certificate.getFile())) {
                    LOG.warn("No certificate file or dynamic certificate data for certificate id {}", certificate.getId());
                    return null;
                }
                LOG.debug("Start SSL with certificate id {}, on listener {}:{} file={}", certificate.getId(), hostPort.host(), hostPort.port(), certificate.getFile());
                keystore = loadKeyStoreFromFile(certificate.getFile(), certificate.getPassword(), basePath);
            } else {
                LOG.debug("Start SSL with dynamic certificate id {}, on listener {}:{}", certificate.getId(), hostPort.host(), hostPort.port());
                keystore = loadKeyStoreData(keystoreContent, certificate.getPassword());
            }
            LOG.debug("Loaded keystore with type: {}, size: {}, aliases: {}", keystore.getType(), keystore.size(), Collections.list(keystore.aliases()));
            return keystore;
        } catch (KeyStoreException | NoSuchAlgorithmException | CertificateException | IOException e) {
            LOG.error(
                    "ERROR loading keystore for certificate {id {}, hostname {}, file {}, mode {}}",
                    certificate.getId(),
                    certificate.getHostname(),
                    certificate.getFile(),
                    certificate.getMode()
            );
            throw e;
        }
    }

    public NetworkListenerConfiguration getConfig() {
        return this.config;
    }

    // the configuration of the server this listener was built from, which may be older than the current one
    RuntimeServerConfiguration getServerConfiguration() {
        return this.currentConfiguration;
    }

    Map<String, String> getKeystoreDigests() {
        return this.keystoreDigests;
    }

    /**
     * Gets the certificates this listener asks OCSP responses for.
     *
     * @return the certificates, empty when OCSP stapling is disabled or this listener does not use SSL
     */
    Set<Certificate> getStapledCertificates() {
        if (!this.config.ssl()) {
            // it builds SSL contexts too, but it never serves them
            return Set.of();
        }
        final AttributeKey<Object> key = AttributeKey.valueOf(Listeners.OCSP_CERTIFICATE_CHAIN);
        return this.sslContexts.values().stream()
                .map(sslContext -> (Certificate) sslContext.attributes().attr(key).get())
                .filter(Objects::nonNull)
                .collect(Collectors.toUnmodifiableSet());
    }

    public int getTotalRequests() {
        return (int) this.totalRequests.get();
    }

    public void setChannel(DisposableServer channel) {
        this.channel = channel;
    }

    public EndpointKey getHostPort() {
        return new EndpointKey(this.config.host(), this.localPort);
    }

    public int getChannelPort() {
        if (this.channel != null) {
            if (this.channel.address() instanceof InetSocketAddress address) {
                return address.getPort();
            }
            LOG.warn("Unexpected channel address {}", this.channel.address());
        }
        return -1;
    }

    public SslContext getDefaultSslContext() {
        return this.sslContexts.get(config.defaultCertificate());
    }

    /**
     * Registers an SNI mapping for every name of every certificate: its id and its configured SANs.
     *
     * @param parentBuilder the builder already configured with the default SSL context
     * @return the same builder
     */
    public reactor.netty.tcp.SslProvider.Builder apply(reactor.netty.tcp.SslProvider.Builder parentBuilder) {
        // SANs first, ids last: a later mapping overwrites an earlier one, so on a shared name the id wins
        sslContexts.forEach((id, context) -> currentConfiguration.getCertificates().get(id).getSubjectAltNames()
                .forEach(san -> addSniMapping(parentBuilder, id, san, context)));
        sslContexts.forEach((id, context) -> addSniMapping(parentBuilder, id, id, context));
        return parentBuilder;
    }

    /**
     * Maps a name to an SSL context, skipping the catch-all, any name Netty rejects and any SAN the loaded certificate does not cover.
     *
     * @param parentBuilder the builder to add the mapping to
     * @param certificateId the id of the certificate the name belongs to
     * @param name          the hostname or wildcard to map
     * @param sslContext    the SSL context to serve for that name
     */
    private void addSniMapping(final reactor.netty.tcp.SslProvider.Builder parentBuilder, final String certificateId, final String name, final SslContext sslContext) {
        if ("*".equals(name)) {
            return;
        }
        final String key;
        try {
            key = sniKey(name);
        } catch (final IllegalArgumentException e) {
            LOG.warn("Skipping invalid SNI name '{}' of certificate {}: {}", name, certificateId, e.getMessage());
            return;
        }
        // a SAN out of sync with the loaded certificate would serve a certificate the client rejects, while the default may cover the name
        if (!name.equals(certificateId) && !covers(sslContext.attributes().attr(CERTIFICATE_NAMES).get(), key)) {
            LOG.warn("Not mapping SAN '{}' of certificate {}: the loaded certificate does not cover it", name, certificateId);
            return;
        }
        parentBuilder.addSniMapping(key, spec -> {
            final reactor.netty.tcp.SslProvider.Builder builder = spec.sslContext(sslContext);
            if (isOcspEnabled()) {
                builder.handlerConfigurator(new OcspSslHandler(sslContext, parent.getOcspStaplingManager()));
            }
        });
    }

    /**
     * Computes the key Netty will use for an SNI name, normalized the same way.
     * <p>
     * Reactor keys its mappings by the raw name and Netty normalizes and validates them only when the listener binds:
     * normalizing here makes equal hosts share one key, and validating here keeps one bad name from failing the whole listener.
     *
     * @param name the hostname or wildcard
     * @return the normalized name
     * @throws IllegalArgumentException if Netty would reject the name
     */
    private static String sniKey(final String name) {
        final String key = IDN.toASCII(name, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.US);
        new DomainWildcardMappingBuilder<>(Boolean.TRUE).add(key, Boolean.TRUE);
        return key;
    }

    /**
     * Tells whether a certificate valid for the given DNS names is valid for a name, wildcards covering a single label.
     *
     * @param certificateNames the lowercase DNS names of the certificate
     * @param key              the normalized name
     * @return whether the certificate is valid for the name
     */
    private static boolean covers(final Set<String> certificateNames, final String key) {
        final int dot = key.indexOf('.');
        return certificateNames.contains(key)
                || !key.startsWith("*.") && dot > 0 && certificateNames.contains("*" + key.substring(dot));
    }

    /**
     * Reads the DNS names a certificate lists as SANs.
     *
     * @param certificate the certificate
     * @return the lowercase DNS names, empty if the certificate has no SAN extension
     * @throws CertificateParsingException if the SAN extension cannot be decoded
     */
    private static Set<String> dnsNames(final X509Certificate certificate) throws CertificateParsingException {
        final Collection<List<?>> names = certificate.getSubjectAlternativeNames();
        if (names == null) {
            return Set.of();
        }
        return names.stream()
                .filter(name -> Integer.valueOf(2).equals(name.get(0))) // dNSName
                .map(name -> ((String) name.get(1)).toLowerCase(Locale.US))
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean isOcspEnabled() {
        return currentConfiguration.isOcspEnabled() && OpenSsl.isOcspSupported();
    }
}
