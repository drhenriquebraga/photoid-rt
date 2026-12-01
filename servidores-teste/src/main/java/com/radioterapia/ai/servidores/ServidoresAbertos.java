package com.radioterapia.ai.servidores;

import java.io.File;

/**
 * Sobe os três servidores de teste em portas fixas, para um teste manual ou
 * para o app rodando no emulador. Escutam SÓ no loopback: o emulador chega ao
 * loopback do computador por 10.0.2.2, e nada fica exposto à rede (nem o
 * firewall do Windows precisa perguntar). Para quando aparece o arquivo PARAR
 * na raiz.
 *
 * Usuário e senha sintéticos, iguais aos dos testes de unidade. Não aponte a
 * raiz para pasta com dado de paciente nem para pasta sincronizada.
 *
 * Uso: ServidoresAbertos raiz [endereco-passivo-ftp]
 *   FTP 2121 · SFTP 2222 · WebDAV http 8088 e https 8443, em /dav
 */
public final class ServidoresAbertos {
    public static final String USUARIO = "photoid-teste";
    public static final String SENHA = "senha-sintetica-1";

    private ServidoresAbertos() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("uso: ServidoresAbertos <raiz> [endereco-passivo-ftp]");
            System.exit(2);
        }
        File raiz = new File(args[0]).getAbsoluteFile();
        String passivo = args.length > 1 ? args[1] : null;
        File ftp = new File(raiz, "ftp");
        File sftp = new File(raiz, "sftp");
        File dav = new File(raiz, "dav");
        File trabalho = new File(raiz, "_trabalho");
        for (File d : new File[] {ftp, sftp, dav, trabalho}) {
            if (!d.isDirectory() && !d.mkdirs()) throw new IllegalStateException(d.toString());
        }
        File parar = new File(raiz, "PARAR");
        if (parar.exists() && !parar.delete()) throw new IllegalStateException("PARAR");

        try (ServidorFtp f = ServidorFtp.subir(ftp, trabalho, "127.0.0.1", 2121, 300, USUARIO, SENHA, passivo);
             ServidorSftp s = ServidorSftp.subir(sftp, new File(trabalho, "chave.ser"), "127.0.0.1", 2222,
                     USUARIO, SENHA);
             ServidorWebDav w = ServidorWebDav.subir(dav, trabalho, "127.0.0.1", 8088, 8443, "10.0.2.2",
                     USUARIO, SENHA)) {
            System.out.println("PRONTO ftp=" + f.porta() + " sftp=" + s.porta()
                    + " dav=" + w.porta() + " davs=" + w.portaTls());
            System.out.flush();
            while (!parar.exists()) Thread.sleep(500);
        }
        System.out.println("PARADO");
    }
}
