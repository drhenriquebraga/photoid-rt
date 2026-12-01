package com.radioterapia.ai.sync

import com.radioterapia.ai.sync.destino.CaminhoRemoto
import org.junit.Assert.assertEquals
import org.junit.Test

class CaminhoRemotoTest {

    @Test fun `relativo continua relativo`() {
        assertEquals("photoid/rt/PHOTOS/X - 1",
            CaminhoRemoto.juntar("photoid/rt", "PHOTOS/X - 1"))
    }

    @Test fun `barra inicial faz o caminho absoluto`() {
        assertEquals("/dados/photoid/PHOTOS/X - 1/foto.jpg",
            CaminhoRemoto.juntar("/dados/photoid/", "PHOTOS/X - 1", "foto.jpg"))
    }

    @Test fun `barra invertida e barra dupla viram uma barra`() {
        assertEquals("/upload/PHOTOS/X",
            CaminhoRemoto.juntar("\\upload\\", "//PHOTOS//X/"))
    }

    @Test fun `caminho remoto vazio grava na raiz do login`() {
        assertEquals("PHOTOS/X", CaminhoRemoto.juntar("", "PHOTOS/X"))
        assertEquals("/PHOTOS/X", CaminhoRemoto.juntar("/", "PHOTOS/X"))
        assertEquals("/", CaminhoRemoto.juntar("/"))
    }

    @Test fun `niveis saem do mais alto ao mais fundo`() {
        assertEquals(listOf("/a", "/a/b", "/a/b/c"), CaminhoRemoto.niveis("/a/b/c"))
        assertEquals(listOf("a", "a/b"), CaminhoRemoto.niveis("a/b"))
        assertEquals(emptyList<String>(), CaminhoRemoto.niveis("/"))
    }
}
