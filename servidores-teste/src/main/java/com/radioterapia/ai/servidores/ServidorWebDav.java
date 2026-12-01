package com.radioterapia.ai.servidores;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.Principal;
import java.util.List;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.authenticator.BasicAuthenticator;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.realm.GenericPrincipal;
import org.apache.catalina.realm.RealmBase;
import org.apache.catalina.servlets.WebdavServlet;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.LoginConfig;
import org.apache.tomcat.util.descriptor.web.SecurityCollection;
import org.apache.tomcat.util.descriptor.web.SecurityConstraint;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;

/**
 * O WebdavServlet do Tomcat em /dav, com autenticação Basic, por HTTP e por
 * HTTPS. O certificado do HTTPS é autoassinado, gerado pelo keytool do JDK
 * para o nome pedido.
 */
public final class ServidorWebDav implements AutoCloseable {
    private static final String SENHA_COFRE = "cofre-sintetico";

    private final Tomcat tomcat;
    private final int porta;
    private final int portaTls;
    private final File cofre;

    private ServidorWebDav(Tomcat tomcat, int porta, int portaTls, File cofre) {
        this.tomcat = tomcat;
        this.porta = porta;
        this.portaTls = portaTls;
        this.cofre = cofre;
    }

    /**
     * @param porta 0 escolhe uma porta livre; idem [portaTls].
     * @param nomeNoCertificado IP ou nome DNS gravado no certificado.
     */
    public static ServidorWebDav subir(File raiz, File trabalho, String endereco, int porta,
                                       int portaTls, String nomeNoCertificado,
                                       String usuario, String senha) throws Exception {
        int p = porta > 0 ? porta : ServidorFtp.portaLivre();
        int pTls = portaTls > 0 ? portaTls : ServidorFtp.portaLivre();
        File cofre = gerarCertificado(trabalho, nomeNoCertificado);

        Tomcat t = new Tomcat();
        File base = new File(trabalho, "tomcat-" + System.nanoTime());
        if (!base.mkdirs()) throw new IllegalStateException("tomcat");
        t.setBaseDir(base.getAbsolutePath());
        t.setPort(p);
        t.getConnector().setProperty("address", endereco);

        Connector tls = new Connector();
        tls.setPort(pTls);
        tls.setScheme("https");
        tls.setSecure(true);
        tls.setProperty("address", endereco);
        tls.setProperty("SSLEnabled", "true");
        SSLHostConfig hospedeiro = new SSLHostConfig();
        SSLHostConfigCertificate certificado =
                new SSLHostConfigCertificate(hospedeiro, SSLHostConfigCertificate.Type.RSA);
        certificado.setCertificateKeystoreFile(cofre.getAbsolutePath());
        certificado.setCertificateKeystorePassword(SENHA_COFRE);
        certificado.setCertificateKeystoreType("PKCS12");
        certificado.setCertificateKeyAlias("photoid");
        hospedeiro.addCertificate(certificado);
        tls.addSslHostConfig(hospedeiro);
        t.getService().addConnector(tls);

        Context ctx = t.addContext("/dav", raiz.getAbsolutePath());
        Wrapper servlet = Tomcat.addServlet(ctx, "webdav", new WebdavServlet());
        // Inicializa já na subida: a tarefa periódica do WebdavServlet roda
        // antes do primeiro pedido e, sem isto, acusa NullPointerException.
        servlet.setLoadOnStartup(1);
        servlet.addInitParameter("readonly", "false");
        servlet.addInitParameter("listings", "true");
        ctx.addServletMappingDecoded("/*", "webdav");
        ctx.setRealm(new RealmBase() {
            @Override
            protected String getPassword(String nome) {
                return usuario.equals(nome) ? senha : null;
            }

            @Override
            protected Principal getPrincipal(String nome) {
                return new GenericPrincipal(nome, List.of("dav"));
            }
        });
        LoginConfig login = new LoginConfig();
        login.setAuthMethod("BASIC");
        login.setRealmName("photoid");
        ctx.setLoginConfig(login);
        ctx.addSecurityRole("dav");
        SecurityConstraint restricao = new SecurityConstraint();
        restricao.addAuthRole("dav");
        SecurityCollection colecao = new SecurityCollection();
        colecao.addPattern("/*");
        restricao.addCollection(colecao);
        ctx.addConstraint(restricao);
        ctx.getPipeline().addValve(new BasicAuthenticator());
        t.start();
        return new ServidorWebDav(t, p, pTls, cofre);
    }

    public int porta() {
        return porta;
    }

    public int portaTls() {
        return portaTls;
    }

    /** Fábrica de socket TLS que confia só no certificado deste servidor. */
    public SSLSocketFactory fabricaQueConfia() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(cofre)) {
            ks.load(in, SENHA_COFRE.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx.getSocketFactory();
    }

    @Override
    public void close() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    private static File gerarCertificado(File trabalho, String nome) throws Exception {
        File cofre = new File(trabalho, "cofre-" + System.nanoTime() + ".p12");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        File keytool = new File(System.getProperty("java.home"), "bin/keytool" + (windows ? ".exe" : ""));
        String san = Character.isDigit(nome.charAt(0)) ? "ip:" + nome : "dns:" + nome;
        Process p = new ProcessBuilder(keytool.getAbsolutePath(), "-genkeypair", "-alias", "photoid",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=" + nome,
                "-ext", "SAN=" + san, "-keystore", cofre.getAbsolutePath(), "-storetype", "PKCS12",
                "-storepass", SENHA_COFRE, "-keypass", SENHA_COFRE)
                .redirectErrorStream(true).start();
        String saida = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IllegalStateException("keytool: " + saida);
        return cofre;
    }
}
