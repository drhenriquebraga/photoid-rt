package com.radioterapia.ai.servidores;

import java.io.File;
import java.util.List;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

/** Apache MINA SSHD com o subsistema SFTP, senha e raiz própria. */
public final class ServidorSftp implements AutoCloseable {
    private final SshServer servidor;

    private ServidorSftp(SshServer servidor) {
        this.servidor = servidor;
    }

    /**
     * @param chave arquivo da chave do servidor; reaproveitado entre subidas.
     * @param porta 0 escolhe uma porta livre.
     */
    public static ServidorSftp subir(File raiz, File chave, String endereco, int porta,
                                     String usuario, String senha) throws Exception {
        SshServer s = SshServer.setUpDefaultServer();
        s.setHost(endereco);
        s.setPort(porta > 0 ? porta : ServidorFtp.portaLivre());
        s.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(chave.toPath()));
        s.setPasswordAuthenticator((u, p, sessao) -> usuario.equals(u) && senha.equals(p));
        s.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        s.setFileSystemFactory(new VirtualFileSystemFactory(raiz.toPath()));
        s.start();
        return new ServidorSftp(s);
    }

    public int porta() {
        return servidor.getPort();
    }

    @Override
    public void close() throws Exception {
        servidor.stop(true);
    }
}
