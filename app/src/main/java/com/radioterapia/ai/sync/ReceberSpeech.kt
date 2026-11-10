package com.radioterapia.ai.sync

import android.content.Context
import com.radioterapia.ai.sync.destino.DestinoSmb
import com.radioterapia.ai.treatment.ProtocoloSpeech
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Recebe somente o acervo SPEECH. Nenhuma operação deste fluxo grava no servidor. */
internal class ReceberSpeech(private val context: Context) {
    data class Paciente(val nome: String, val prontuario: String)

    data class Resumo(
        val copiados: Int = 0,
        val pacientes: Int = 0,
        val conflitos: Int = 0,
        val falhas: Int = 0,
        val incompleto: Boolean = false,
        val ignorados: Int = 0,
        val semEspaco: Boolean = false,
    )

    /** Sem paciente explícito, percorre a raiz a partir do último prontuário visitado. */
    fun sincronizar(perfil: PerfilSync, paciente: Paciente? = null,
                    continuar: () -> Boolean = { true }): Resumo {
        if (!perfil.ativo || !perfil.usaIntegracaoSpeech() || !perfil.utilizavel()) return Resumo()
        if (!TRAVA.tryLock()) return Resumo(incompleto = true)
        try {
            val cfg = SyncConfig(context)
            val perfis = PerfilStore(context)
            val senha = perfis.senha(perfil.id)
            var verificadoEm = 0L
            var vigente = false
            fun autoriza(): Boolean {
                if (!continuar() || !cfg.ativo) return false
                val agora = System.nanoTime()
                if (verificadoEm == 0L || agora - verificadoEm >= TimeUnit.SECONDS.toNanos(1)) {
                    vigente = perfis.obter(perfil.id)?.semEstado() == perfil.semEstado() &&
                        perfis.senha(perfil.id) == senha
                    verificadoEm = agora
                }
                return vigente
            }
            if (!autoriza()) return Resumo()
            val rodada = Rodada(::autoriza)
            val acervo = AcervoSpeech(context)
            val destino = DestinoSmb(perfil, senha)
            try {
                acervo.expirar()
                rodada.conferir()
                val candidatas = destino.listarCandidatasSpeech()
                val grupos = candidatas.groupBy { candidata ->
                    PastaPacienteSmb.prontuarioDaCandidata(candidata.nome)?.let(PastaPacienteSmb::chaveProntuario)
                }
                val alvos = if (paciente != null) listOf(paciente) else {
                    val encontrados = grupos.values.mapNotNull { grupo ->
                        grupo.firstNotNullOfOrNull { PastaPacienteSmb.identificar(it.nome) }
                            ?.let { Paciente(it.nome, it.prontuario) }
                    }
                    ordemGlobal(encontrados, acervo.cursor(perfil))
                }

                for (alvo in alvos) {
                    rodada.conferir()
                    val chave = PastaPacienteSmb.chaveProntuario(alvo.prontuario)
                    rodada.pacientes++
                    try {
                        val pastas = if (paciente == null) grupos[chave].orEmpty() else candidatas
                        receberPaciente(perfil, alvo, pastas, acervo, destino, rodada)
                    } catch (e: InterruptedIOException) {
                        throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: AcervoSpeech.SemEspaco) {
                        throw e
                    } catch (_: Exception) {
                        rodada.falhas++
                    } finally {
                        // Se este paciente sozinho consumir a rodada, o próximo
                        // terá a vez primeiro. Seus arquivos completos ficam no disco.
                        if (paciente == null && autoriza()) {
                            acervo.avancarCursor(perfil, AcervoSpeech.chavePaciente(alvo.prontuario))
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: InterruptedIOException) {
                rodada.incompleto = true
            } catch (_: AcervoSpeech.SemEspaco) {
                rodada.incompleto = true
                rodada.semEspaco = true
            } catch (_: Exception) {
                rodada.falhas++
            } finally {
                destino.fechar()
            }
            return rodada.resumo()
        } finally {
            TRAVA.unlock()
        }
    }

    private fun receberPaciente(perfil: PerfilSync, paciente: Paciente, candidatas: List<PastaPacienteSmb.Candidata>,
                                acervo: AcervoSpeech, destino: DestinoSmb, rodada: Rodada) {
        val identificadas = PastaPacienteSmb.resolver(paciente.nome, paciente.prontuario,
            candidatas, incluirVariantes = true)
        rodada.conferir()
        when (identificadas) {
            PastaPacienteSmb.Resultado.Conflito -> {
                acervo.registrarConflito(perfil, paciente.prontuario, conflito = true)
                rodada.conflitos++
                return
            }
            PastaPacienteSmb.Resultado.Ausente -> return
            is PastaPacienteSmb.Resultado.Encontrada -> Unit
        }
        acervo.registrarConflito(perfil, paciente.prontuario, conflito = false)

        val dias = (listOf(identificadas.pasta) + identificadas.irmas).flatMap { pasta ->
            rodada.conferir()
            destino.listarPastaSpeech(pasta).filter { it.diretorio && acervo.diaNaJanela(it.nome) }
                .map { pasta to it.nome }
        }.sortedWith(compareByDescending<Pair<String, String>> { it.second }.thenBy { it.first })
        val cursor = acervo.cursorPaciente(perfil, paciente.nome, paciente.prontuario)
        for ((pasta, dia) in ordemDias(dias, cursor)) {
            rodada.conferir()
            try {
                val sessoes = destino.listarPastaSpeech(pasta, dia)
                    .mapNotNull { ProtocoloSpeech.sessao(pasta, dia, it) }
                    .sortedWith(ProtocoloSpeech.ordemSessoes)
                for (sessao in sessoes) receberSessao(perfil, paciente, sessao, acervo, destino, rodada)
            } finally {
                if (rodada.permitida()) {
                    acervo.avancarCursorPaciente(perfil, paciente.nome, paciente.prontuario,
                        AcervoSpeech.chaveDia(pasta, dia))
                }
            }
        }
    }

    private fun receberSessao(perfil: PerfilSync, paciente: Paciente, sessao: ProtocoloSpeech.Sessao,
                              acervo: AcervoSpeech, destino: DestinoSmb, rodada: Rodada) {
        rodada.conferir()
        val caminho = listOf(sessao.pastaPaciente, sessao.pastaDia, sessao.pasta)
        val entradas = destino.listarPastaSpeech(*caminho.toTypedArray())
        val arquivos = entradas.filterNot { it.diretorio }.map { (caminho + it.nome) to it }.toMutableList()
        if (entradas.any { it.diretorio && it.nome == "imagens" }) {
            rodada.conferir()
            val pai = caminho + "imagens"
            arquivos += destino.listarPastaSpeech(*pai.toTypedArray()).filterNot { it.diretorio }
                .map { (pai + it.nome) to it }
        }
        val porPrioridade = arquivos.sortedWith(compareBy({ prioridade(it.second.nome) }, { it.second.nome }))
        for ((segmentos, entrada) in porPrioridade) {
            rodada.conferir()
            val limite = AcervoSpeech.limiteArquivo(segmentos)
            if (limite <= 0L) continue
            if (entrada.tamanho !in 0..limite) { rodada.ignorados++; continue }
            val (nome, prontuario) = paciente
            if (acervo.atualizado(perfil, nome, prontuario, segmentos, entrada)) continue
            rodada.reservar(entrada.tamanho)
            try {
                if (acervo.guardar(perfil, nome, prontuario, segmentos, entrada, rodada::autorizada) { saida ->
                        destino.copiarArquivoSpeech(segmentos, entrada, limite, saida, rodada::autorizada)
                    }) rodada.copiados++
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: AcervoSpeech.SemEspaco) {
                throw e
            } catch (_: Exception) {
                rodada.falhas++
            }
        }
    }

    private class Rodada(private val autoriza: () -> Boolean) {
        private val iniciou = System.nanoTime()
        private var bytes = 0L
        var copiados = 0
        var pacientes = 0
        var conflitos = 0
        var falhas = 0
        var incompleto = false
        var ignorados = 0
        var semEspaco = false

        fun autorizada(): Boolean = autoriza() && System.nanoTime() - iniciou < PRAZO_NS

        fun permitida(): Boolean = autoriza()

        fun conferir() {
            if (!autorizada()) throw InterruptedIOException()
        }

        fun reservar(tamanho: Long) {
            if (tamanho > MAX_RODADA_BYTES - bytes) throw InterruptedIOException()
            bytes += tamanho
        }

        fun resumo(): Resumo = Resumo(copiados, pacientes, conflitos, falhas, incompleto, ignorados, semEspaco)
    }

    companion object {
        private val TRAVA = ReentrantLock()
        private val PRAZO_NS = TimeUnit.MINUTES.toNanos(2)
        private const val MAX_RODADA_BYTES = 256L * 1024 * 1024

        internal fun ordemGlobal(pacientes: List<Paciente>, cursor: String?): List<Paciente> {
            val ordenados = pacientes.map { AcervoSpeech.chavePaciente(it.prontuario) to it }.sortedBy { it.first }
            val (depois, antes) = ordenados.partition { cursor == null || it.first > cursor }
            return (depois + antes).map { it.second }
        }

        internal fun ordemDias(dias: List<Pair<String, String>>, cursor: String?): List<Pair<String, String>> {
            if (cursor == null) return dias
            val anterior = dias.indexOfFirst { AcervoSpeech.chaveDia(it.first, it.second) == cursor }
            if (anterior < 0) return dias
            val proximo = anterior + 1
            return dias.drop(proximo) + dias.take(proximo)
        }

        private fun prioridade(nome: String): Int = when (nome.substringAfterLast('.').lowercase(Locale.ROOT)) {
            "txt" -> 0
            "jpg" -> 1
            "pdf" -> 2
            else -> 3
        }
    }
}
