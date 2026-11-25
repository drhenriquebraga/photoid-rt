package com.radioterapia.ai.ui

/** Pagina somente a apresentação; busca e seleção continuam vendo todo o resultado. */
internal class PaginaHistorico<T>(itens: List<T>, private val tamanhoPagina: Int = 20) {
    private val todos = itens.toList()
    var resultados: List<T> = todos
        private set
    var quantidadeVisivel = minOf(tamanhoPagina, todos.size)
        private set

    init { require(tamanhoPagina > 0) }

    operator fun get(posicao: Int): T {
        require(posicao in 0 until quantidadeVisivel)
        return resultados[posicao]
    }

    fun filtrar(aceitar: (T) -> Boolean) {
        resultados = todos.filter(aceitar)
        quantidadeVisivel = minOf(tamanhoPagina, resultados.size)
    }

    fun carregarMais(): Boolean {
        val anterior = quantidadeVisivel
        quantidadeVisivel = minOf(resultados.size.toLong(), anterior.toLong() + tamanhoPagina).toInt()
        return anterior != quantidadeVisivel
    }

    fun garantirQuantidadeVisivel(quantidade: Int) {
        if (quantidade <= quantidadeVisivel) return
        val paginas = (quantidade.toLong() + tamanhoPagina - 1) / tamanhoPagina
        quantidadeVisivel = minOf(resultados.size.toLong(), paginas * tamanhoPagina).toInt()
    }
}
