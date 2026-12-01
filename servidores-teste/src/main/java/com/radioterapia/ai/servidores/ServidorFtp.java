package com.radioterapia.ai.servidores;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;

import org.apache.ftpserver.DataConnectionConfigurationFactory;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.ftplet.UserManager;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.usermanager.ClearTextPasswordEncryptor;
import org.apache.ftpserver.usermanager.PropertiesUserManagerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;

/** Apache FtpServer com um usuário, raiz própria e escrita liberada. */
public final class ServidorFtp implements AutoCloseable {
    private final FtpServer servidor;
    private final int porta;

    private ServidorFtp(FtpServer servidor, int porta) {
        this.servidor = servidor;
        this.porta = porta;
    }

    /**
     * @param porta 0 escolhe uma porta livre.
     * @param ociosoSegundos o servidor fecha a sessão parada por mais tempo.
     * @param enderecoPassivo endereço anunciado no PASV; nulo, o da conexão.
     */
    public static ServidorFtp subir(File raiz, File trabalho, String endereco, int porta,
                                    int ociosoSegundos, String usuario, String senha,
                                    String enderecoPassivo) throws Exception {
        int efetiva = porta > 0 ? porta : portaLivre();
        PropertiesUserManagerFactory fabricaUsuarios = new PropertiesUserManagerFactory();
        File arquivoUsuarios = new File(trabalho, "usuarios-" + System.nanoTime() + ".properties");
        if (!arquivoUsuarios.createNewFile()) throw new IllegalStateException("usuarios");
        fabricaUsuarios.setFile(arquivoUsuarios);
        fabricaUsuarios.setPasswordEncryptor(new ClearTextPasswordEncryptor());
        UserManager usuarios = fabricaUsuarios.createUserManager();
        BaseUser u = new BaseUser();
        u.setName(usuario);
        u.setPassword(senha);
        u.setHomeDirectory(raiz.getAbsolutePath());
        u.setAuthorities(List.<Authority>of(new WritePermission()));
        usuarios.save(u);

        ListenerFactory escuta = new ListenerFactory();
        escuta.setServerAddress(endereco);
        escuta.setPort(efetiva);
        escuta.setIdleTimeout(ociosoSegundos);
        if (enderecoPassivo != null) {
            DataConnectionConfigurationFactory dados = new DataConnectionConfigurationFactory();
            dados.setPassiveExternalAddress(enderecoPassivo);
            escuta.setDataConnectionConfiguration(dados.createDataConnectionConfiguration());
        }
        FtpServerFactory fabrica = new FtpServerFactory();
        fabrica.addListener("default", escuta.createListener());
        fabrica.setUserManager(usuarios);
        FtpServer s = fabrica.createServer();
        s.start();
        return new ServidorFtp(s, efetiva);
    }

    public int porta() {
        return porta;
    }

    @Override
    public void close() {
        servidor.stop();
    }

    /**
     * Porta livre procurada SÓ no loopback. Um ServerSocket(0) sem endereço
     * escuta em todas as interfaces, e isso basta para o firewall do Windows
     * perguntar se o Java pode receber conexões da rede.
     */
    static int portaLivre() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }
}
