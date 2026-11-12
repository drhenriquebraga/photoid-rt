package com.radioterapia.ai.treatment

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.Toast
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.viewpager2.widget.ViewPager2
import com.radioterapia.ai.BuildConfig
import com.radioterapia.ai.MainActivity
import com.radioterapia.ai.R
import com.radioterapia.ai.voice.ConsultaVozDisponibilidade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tela de visualização das fotos do paciente em tratamento (módulo Paperless).
 *
 * Layout:
 *  - Cabeçalho: nome do paciente + dropdown se houver múltiplas simulações
 *  - Esquerda: foto rosto (cima) + foto etiqueta (baixo)
 *  - Direita: carrossel iniciando por acessórios e seguindo posicionamentos
 *  - Rodapé: botão "Adicionar foto durante tratamento"
 *
 * Em paisagem (tablet): split horizontal.
 * Em retrato: tudo empilhado.
 */
class PatientViewerActivity : com.radioterapia.ai.BaseActivity() {

    override fun tituloPadrao(): String = getString(if (menuConfirmado) R.string.patient_actions else R.string.treatment)

    private lateinit var fetcher: TreatmentPhotoFetcher

    private lateinit var nomePaciente: String
    private lateinit var prontuario: String
    private val menuConfirmado get() = intent.getBooleanExtra(MainActivity.EXTRA_PACIENTE_CONFIRMADO, false)
    private val nascimentoConfirmado get() = intent.getStringExtra(EXTRA_NASCIMENTO).orEmpty()
    private var leituraFotos: Job? = null
    private var pingConsultaVoz: Job? = null
    private var btnConsultaVoz: ImageButton? = null
    private var resumoEmPrimeiroPlano = false
    private val conectividadeVoz by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callbackRedeVoz: ConnectivityManager.NetworkCallback? = null
    private var redeVoz: Network? = null
    private var redeVozValidada = false
    private val patientCache by lazy { com.radioterapia.ai.patient.PatientCache(this) }

    private lateinit var txtNome: TextView
    private lateinit var txtMeta: TextView
    private lateinit var spinnerSim: Spinner
    private lateinit var rowSimSelector: View
    private lateinit var imgDocs: android.widget.ImageView
    private lateinit var frameDocs: View
    private var rotulosAtuais: List<String> = emptyList()
    private var callbackRegistrado = false
    private lateinit var imgEtiqueta: ImageView
    private lateinit var imgPosic: ImageView
    private lateinit var viewPagerCarrossel: ViewPager2
    private lateinit var imgVisorUnico: ImageView
    private lateinit var txtVisorUnicoLabel: TextView
    private lateinit var btnVoltarCarrossel: Button
    private lateinit var txtCarrosselInfo: TextView
    private lateinit var progresso: ProgressBar
    private lateinit var layoutVazio: LinearLayout
    /** PDF da simulação exibida no carrossel (para o popup de ações). */
    private var pdfAtualCarrossel: java.io.File? = null
    private lateinit var txtOrigem: TextView
    private lateinit var btnAbrirPdf: ImageButton
    private lateinit var txtViewerPaciente: TextView
    private lateinit var painelSpeech: View
    private lateinit var txtSpeechEstado: TextView
    private lateinit var btnRegistrosSpeech: View
    private lateinit var btnServidorSpeech: View
    private lateinit var btnCopiarSpeech: View
    private lateinit var dialogoSpeech: ConsultaSpeechDialog
    private var estadoSpeech = ConsultaSpeech.Disponibilidade(false, emptyList())

    private var simulacoes: List<TreatmentPhotoFetcher.Simulacao> = emptyList()
    private var simulacaoAtual: TreatmentPhotoFetcher.Simulacao? = null


    /** Qual bloco está no visor — preservado na rotação (C6/M2). */
    private var blocoAtual = BLOCO_RESUMO
    /** Página do carrossel — preservada na rotação. */
    private var paginaCarrossel = 0
    /** Para cada página do carrossel único, a miniatura correspondente. */
    private val blocoDaPagina = mutableListOf<Int>()
    /** Primeira página de cada bloco (clique na miniatura salta para cá). */
    private val paginaDoBloco = mutableMapOf<Int, Int>()
    /** Listas do carrossel único, guardadas para navegação entre blocos. */
    private var fotosUnificadas: List<TreatmentPhotoFetcher.FotoInfo> = emptyList()
    private var rotulosUnificados: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_patient_viewer)

        nomePaciente = intent.getStringExtra(EXTRA_NOME) ?: ""
        prontuario = intent.getStringExtra(EXTRA_PRONTUARIO) ?: ""
        configurarVoltar()
        savedInstanceState?.let {
            blocoAtual = it.getInt(ST_BLOCO, BLOCO_RESUMO)
            paginaCarrossel = it.getInt(ST_PAGINA, 0)
        }

        fetcher = TreatmentPhotoFetcher(this)

        txtNome = findViewById(R.id.txtPvNome)
        txtMeta = findViewById(R.id.txtPvMeta)
        spinnerSim = findViewById(R.id.spinnerSim)
        rowSimSelector = findViewById(R.id.rowSimSelector)
        imgEtiqueta = findViewById(R.id.imgPvEtiqueta)
        imgPosic = findViewById(R.id.imgPvPosic)
        imgDocs = findViewById(R.id.imgPvDocs)
        frameDocs = findViewById(R.id.frameThumbDocs)
        viewPagerCarrossel = findViewById(R.id.viewPagerCarrossel)
        imgVisorUnico = findViewById(R.id.imgPvVisorUnico)
        txtVisorUnicoLabel = findViewById(R.id.txtVisorUnicoLabel)
        btnVoltarCarrossel = findViewById(R.id.btnVoltarCarrossel)
        txtCarrosselInfo = findViewById(R.id.txtCarrosselInfo)
        progresso = findViewById(R.id.progressPv)
        layoutVazio = findViewById(R.id.layoutPvVazio)
        txtOrigem = findViewById(R.id.txtPvOrigem)
        btnAbrirPdf = findViewById(R.id.btnAbrirPdf)
        txtViewerPaciente = findViewById(R.id.txtViewerPaciente)
        dialogoSpeech = ConsultaSpeechDialog(this)
        painelSpeech = findViewById(R.id.layoutSpeechResumo)
        txtSpeechEstado = findViewById(R.id.txtSpeechEstado)
        btnRegistrosSpeech = findViewById<View>(R.id.btnRegistrosSpeech).apply {
            setOnClickListener { dialogoSpeech.abrirLocais(estadoSpeech.locais) }
        }
        btnServidorSpeech = findViewById<View>(R.id.btnServidorSpeech).apply {
            setOnClickListener { dialogoSpeech.abrir(nomePaciente, prontuario) }
        }
        btnCopiarSpeech = findViewById<View>(R.id.btnCopiarSpeech).apply {
            setOnClickListener { dialogoSpeech.copiar(nomePaciente, prontuario, ::consultarEstadoSpeech) }
        }

        txtNome.text = nomePaciente
        txtMeta.text = if (prontuario.isNotBlank())
            getString(R.string.viewer_record, prontuario) else ""
        // Identificação do paciente exibida na faixa cinza inferior dos visores
        txtViewerPaciente.text = montarIdentificacao()

        btnVoltarCarrossel.setOnClickListener { mostrarCarrossel() }
        findViewById<View>(R.id.btnEditarFotosPaciente).setOnClickListener { abrirAdicionarFoto() }
        findViewById<View>(R.id.btnEditarDadosSimulacao).setOnClickListener { abrirEditarSimulacao() }
        if (menuConfirmado) configurarMenuPaciente()
    }

    override fun onResume() {
        super.onResume()
        resumoEmPrimeiroPlano = true
        atualizarPingConsultaVoz()
        carregarFotos()
        consultarEstadoSpeech()
    }

    override fun onPause() {
        resumoEmPrimeiroPlano = false
        atualizarPingConsultaVoz()
        super.onPause()
    }

    override fun onStop() {
        leituraFotos?.cancel()
        dialogoSpeech.fechar()
        super.onStop()
    }

    override fun onDestroy() {
        dialogoSpeech.destruir()
        super.onDestroy()
    }

    private fun consultarEstadoSpeech() {
        if (nomePaciente.isBlank() || prontuario.isBlank()) return
        dialogoSpeech.verificarDisponibilidade(nomePaciente, prontuario) {
            estadoSpeech = it
            atualizarPainelSpeech()
        }
    }

    private fun atualizarPainelSpeech() {
        val noResumo = blocoAtual == BLOCO_RESUMO || layoutVazio.visibility == View.VISIBLE
        if (menuConfirmado) findViewById<View>(R.id.layoutAcoesMenuPaciente).visibility =
            if (noResumo) View.VISIBLE else View.GONE
        atualizarPingConsultaVoz()
        val temCopia = estadoSpeech.locais.isNotEmpty()
        val online = estadoSpeech.online
        painelSpeech.visibility = if (noResumo && (temCopia || online)) View.VISIBLE else View.GONE
        txtSpeechEstado.text = estadoSpeech.ultimaData?.let { getString(R.string.speech_local_latest, it) }
            ?: getString(R.string.speech_local_empty)
        btnRegistrosSpeech.visibility = if (temCopia) View.VISIBLE else View.GONE
        btnServidorSpeech.visibility = if (online) View.VISIBLE else View.GONE
        btnCopiarSpeech.visibility = if (online) View.VISIBLE else View.GONE
    }

    private fun atualizarPingConsultaVoz() {
        val botao = btnConsultaVoz ?: return
        val menu = findViewById<View>(R.id.layoutAcoesMenuPaciente)
        if (!resumoEmPrimeiroPlano || menu.visibility != View.VISIBLE) {
            pingConsultaVoz?.cancel()
            pingConsultaVoz = null
            val callback = callbackRedeVoz
            callbackRedeVoz = null
            if (callback != null) runCatching { conectividadeVoz?.unregisterNetworkCallback(callback) }
            botao.isEnabled = false
            return
        }
        if (callbackRedeVoz != null || pingConsultaVoz?.isActive == true) return
        val conectividade = conectividadeVoz ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = atualizarNaTela(disponivel = network)
            override fun onLost(network: Network) = atualizarNaTela(perdida = network)
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = atualizarNaTela()

            private fun atualizarNaTela(disponivel: Network? = null, perdida: Network? = null) {
                runOnUiThread {
                    if (callbackRedeVoz === this) atualizarEstadoRedeVoz(disponivel, perdida)
                }
            }
        }
        try {
            conectividade.registerDefaultNetworkCallback(callback)
            callbackRedeVoz = callback
        } catch (_: RuntimeException) {
            // Sem callback do sistema, a checagem periódica continua disponível.
        }
        atualizarEstadoRedeVoz(inicial = true)
    }

    private fun atualizarEstadoRedeVoz(disponivel: Network? = null, perdida: Network? = null,
                                       inicial: Boolean = false) {
        val botao = btnConsultaVoz ?: return
        val conectividade = conectividadeVoz ?: return
        val rede = (disponivel ?: conectividade.activeNetwork)?.takeUnless { it == perdida }
        val validada = rede?.let {
            conectividade.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } == true
        val mudou = rede != redeVoz || validada != redeVozValidada
        if (!inicial && !mudou) return
        redeVoz = rede
        redeVozValidada = validada
        if (!inicial) ConsultaVozDisponibilidade.invalidar()
        pingConsultaVoz?.cancel()
        pingConsultaVoz = null
        botao.isEnabled = false
        if (rede == null && callbackRedeVoz != null) return

        val contexto = applicationContext
        pingConsultaVoz = CoroutineScope(Dispatchers.Main.immediate).launch {
            // onAvailable e onCapabilitiesChanged podem chegar juntos na troca de rede.
            if (!inicial) delay(600L)
            while (isActive) {
                botao.isEnabled = ConsultaVozDisponibilidade.disponivelRecentemente(contexto)
                botao.isEnabled = withContext(Dispatchers.IO) { ConsultaVozDisponibilidade.verificar(contexto) }
                delay(60_000L)
            }
        }
    }

    // C6/M2: a Activity é recriada ao girar; sem isto o carrossel voltava
    // sempre para a primeira foto e o bloco selecionado se perdia.
    /**
     * O botão voltar do sistema retorna ao RESUMO quando há uma foto ou
     * o carrossel em destaque — só sai do paciente estando já no resumo.
     */
    private fun configurarVoltar() {
        onBackPressedDispatcher.addCallback(this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val sim = simulacaoAtual
                    if (blocoAtual != BLOCO_RESUMO && sim != null) mostrarResumo(sim)
                    else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            })
    }

    override fun acaoToolbar(): Int = R.drawable.ic_more_actions
    override fun aoTocarAcaoToolbar() { abrirPopupAcoes() }

    override fun aoTocarVoltarToolbar() {
        val sim = simulacaoAtual
        if (blocoAtual != BLOCO_RESUMO && sim != null) mostrarResumo(sim) else finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(ST_BLOCO, blocoAtual)
        outState.putInt(ST_PAGINA, paginaCarrossel)
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun configurarMenuPaciente() {
        findViewById<TextView>(R.id.txtMenuPacienteNome).text = nomePaciente
        val nascimento = nascimentoConfirmado.ifBlank { cadastroDestePaciente()?.nascimento.orEmpty() }
        findViewById<TextView>(R.id.txtMenuPacienteIdentidade).text = buildList {
            if (prontuario.isNotBlank()) add(getString(R.string.patient_record, prontuario))
            if (nascimento.isNotBlank()) add(getString(R.string.patient_birth, nascimento))
        }.joinToString(" · ")
        findViewById<TextView>(R.id.txtPvVazio).setText(R.string.patient_no_simulation)
        findViewById<View>(R.id.btnMenuIniciarSimulacao).setOnClickListener { resimularPaciente() }
        if (BuildConfig.CONSULTA_VOZ && nomePaciente.isNotBlank() && prontuario.isNotBlank()) {
            btnConsultaVoz = findViewById<ImageButton>(R.id.btnMenuNovaConsulta).apply {
                visibility = View.VISIBLE
                isEnabled = false
                setOnClickListener {
                    if (!ConsultaVozDisponibilidade.disponivelRecentemente(applicationContext)) {
                        isEnabled = false
                        atualizarEstadoRedeVoz(inicial = true)
                        return@setOnClickListener
                    }
                    val destino = Intent().setClassName(this@PatientViewerActivity,
                        "com.radioterapia.ai.voice.ConsultaVozActivity")
                        .putExtra(EXTRA_NOME, nomePaciente).putExtra(EXTRA_PRONTUARIO, prontuario)
                        .putExtra(EXTRA_NASCIMENTO, nascimento)
                    try { startActivity(destino) } catch (_: ActivityNotFoundException) {
                        Toast.makeText(this@PatientViewerActivity, R.string.error, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        val etiqueta = MainActivity.etiquetaDoCache(this,
            intent.getStringExtra(MainActivity.EXTRA_ETIQUETA_CONFIRMADA).orEmpty())
        if (etiqueta != null) {
            val miniatura = findViewById<ImageView>(R.id.imgMenuEtiquetaConfirmada)
            val amostra = BitmapFactory.Options().apply { inSampleSize = 8 }
            val imagem = BitmapFactory.decodeFile(etiqueta.absolutePath, amostra)
            if (imagem != null) {
                miniatura.setImageBitmap(imagem)
                miniatura.visibility = View.VISIBLE
                miniatura.setOnClickListener {
                    val fonte = MainActivity.etiquetaDoCache(this, etiqueta.absolutePath) ?: return@setOnClickListener
                    val opcoes = BitmapFactory.Options().apply { inSampleSize = 3 }
                    val ampliada = ImageView(this).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageBitmap(BitmapFactory.decodeFile(fonte.absolutePath, opcoes))
                    }
                    AlertDialog.Builder(this).setTitle(R.string.cat_label).setView(ampliada)
                        .setPositiveButton(R.string.close, null).show()
                }
            }
        }
        atualizarPainelSpeech()
    }

    private fun carregarFotos() {
        leituraFotos?.cancel()
        if (simulacoes.isEmpty()) progresso.visibility = View.VISIBLE
        leituraFotos = CoroutineScope(Dispatchers.Main).launch {
            val locais = withContext(Dispatchers.IO) {
                fetcher.buscarSimulacoesLocais(nomePaciente, prontuario,
                    identidadeConfirmada = menuConfirmado, incluirSemFotos = true)
            }
            if (menuConfirmado) {
                progresso.visibility = View.GONE
                aplicarListaSimulacoes(locais)
            }
            val complemento = withContext(Dispatchers.IO) {
                fetcher.buscarSimulacoes(nomePaciente, prontuario, identidadeConfirmada = menuConfirmado)
            }
            progresso.visibility = View.GONE
            // O backup conserva fotos excluídas por contrato. Só a simulação
            // explicitamente editada neste tablet usa a versão local: voltar
            // da edição não pode ressuscitar a imagem antiga do servidor.
            val todas = com.radioterapia.ai.util.EdicaoFotosLocais.preferir(
                this@PatientViewerActivity, complemento.ifEmpty { locais }, locais)
            if (!menuConfirmado || todas != locais) aplicarListaSimulacoes(todas)
        }
    }

    private fun aplicarListaSimulacoes(novas: List<TreatmentPhotoFetcher.Simulacao>) {
        val anterior = simulacaoAtual
        simulacoes = novas
        findViewById<View>(R.id.layoutAcoesEdicaoPaciente).visibility =
            if (simulacoes.isEmpty()) View.GONE else View.VISIBLE
        layoutVazio.visibility = if (simulacoes.isEmpty()) View.VISIBLE else View.GONE
        if (menuConfirmado) {
            val visibilidade = if (simulacoes.isEmpty()) View.GONE else View.VISIBLE
            findViewById<View>(R.id.layoutVisorPaciente).visibility = visibilidade
            findViewById<View>(R.id.layoutMiniaturasPaciente).visibility = visibilidade
        }
        if (simulacoes.isEmpty()) {
            simulacaoAtual = null
            rowSimSelector.visibility = View.GONE
            txtOrigem.visibility = View.GONE
            btnAbrirPdf.isEnabled = false
            atualizarPainelSpeech()
            return
        }
        if (simulacoes.size > 1) {
            rowSimSelector.visibility = View.VISIBLE
            val variasPastas = simulacoes.map { it.nomePastaCompleto }.distinct().size > 1
            val rotulos = simulacoes.map { sim ->
                val data = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(sim.timestampPrincipal))
                val rotulo = if (sim.numeroSimulacao == 1) getString(R.string.sim_original, data)
                    else getString(R.string.sim_new, sim.numeroSimulacao - 1, data)
                if (variasPastas) "$rotulo · ${sim.nomePastaCompleto}" else rotulo
            }
            val adapterSpin = ArrayAdapter(this, R.layout.spinner_item_sim, rotulos)
            adapterSpin.setDropDownViewResource(R.layout.spinner_dropdown_sim)
            spinnerSim.onItemSelectedListener = null
            spinnerSim.adapter = adapterSpin
            val posicao = simulacoes.indexOfFirst {
                anterior != null && it.nomePastaCompleto == anterior.nomePastaCompleto &&
                    it.numeroSimulacao == anterior.numeroSimulacao
            }.coerceAtLeast(0)
            spinnerSim.setSelection(posicao)
            spinnerSim.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    simulacoes.getOrNull(position)?.let { if (it != simulacaoAtual) renderizarSimulacao(it) }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            val escolhida = simulacoes[posicao]
            if (escolhida != simulacaoAtual) renderizarSimulacao(escolhida)
        } else {
            rowSimSelector.visibility = View.GONE
            renderizarSimulacao(simulacoes[0])
        }
    }

    private fun renderizarSimulacao(sim: TreatmentPhotoFetcher.Simulacao) {
        simulacaoAtual = sim
        layoutVazio.visibility = View.GONE
        btnAbrirPdf.isEnabled = true

        // Origem (servidor/tablet) não é mais exibida — uso local é comum e o
        // alerta passava impressão de erro. Foco do RT Check é a visualização.

        // Ações rápidas do paciente (⋮): sempre visível no carrossel;
        // "Mostrar PDF" avisa se o arquivo não existir localmente.
        pdfAtualCarrossel = sim.arquivoPdfLocal?.takeIf { it.exists() }
        // O ⋮ vive na BARRA DE TÍTULO (acaoToolbar), não flutuando sobre a foto.
        btnAbrirPdf.visibility = View.GONE

        val opt = BitmapFactory.Options().apply { inSampleSize = 2 }

        // Miniatura do ROSTO: primeira posição do carrossel único.
        val imgMiniRosto = findViewById<android.widget.ImageView>(R.id.imgPvRosto)
        val rostoFile = sim.rosto?.arquivoLocal
        if (rostoFile != null && rostoFile.exists()) {
            imgMiniRosto.setImageBitmap(BitmapFactory.decodeFile(rostoFile.absolutePath, opt))
        } else {
            imgMiniRosto.setImageResource(R.drawable.bg_sem_foto)
        }
        imgMiniRosto.setOnClickListener { irParaBloco(R.id.frameThumbRosto) }
        findViewById<View>(R.id.frameThumbRosto).setOnClickListener { imgMiniRosto.performClick() }

        // Miniatura Etiqueta (clicável → visor grande)
        val etiqFile = sim.etiqueta?.arquivoLocal
        if (etiqFile != null) {
            imgEtiqueta.setImageBitmap(BitmapFactory.decodeFile(etiqFile.absolutePath, opt))
            imgEtiqueta.setOnClickListener { irParaBloco(R.id.frameThumbEtiqueta) }
            findViewById<View>(R.id.frameThumbEtiqueta).setOnClickListener { imgEtiqueta.performClick() }
        } else {
            imgEtiqueta.setImageResource(R.drawable.bg_sem_foto)
            imgEtiqueta.setOnClickListener(null)
        }

        // Carrossel ÚNICO e contínuo — etiqueta, posicionamentos,
        // acessórios e impressos numa sequência só. Rolar atravessa os blocos e
        // apenas o realce da miniatura acompanha; rolar antes do primeiro volta
        // ao RESUMO. `blocoDaPagina` diz a qual miniatura cada página pertence.
        val carrossel = mutableListOf<TreatmentPhotoFetcher.FotoInfo>()
        val rotulosCarrossel = mutableListOf<String>()
        blocoDaPagina.clear()
        sim.rosto?.let {
            carrossel.add(it); rotulosCarrossel.add(getString(R.string.cat_face))
            blocoDaPagina.add(R.id.frameThumbRosto)
        }
        sim.etiqueta?.let {
            carrossel.add(it); rotulosCarrossel.add(getString(R.string.cat_label))
            blocoDaPagina.add(R.id.frameThumbEtiqueta)
        }
        sim.posicionamentos.forEachIndexed { i, f ->
            carrossel.add(f); rotulosCarrossel.add("${getString(R.string.cat_positioning)}.${i + 1}")
            blocoDaPagina.add(R.id.frameThumbPosic)
        }
        sim.acessoriosLista.forEachIndexed { i, f ->
            carrossel.add(f); rotulosCarrossel.add("${getString(R.string.cat_accessories)}.${i + 1}")
            blocoDaPagina.add(R.id.frameThumbPosic)
        }
        sim.documentos.forEachIndexed { i, f ->
            carrossel.add(f); rotulosCarrossel.add("${getString(R.string.docs_viewer_label)}.${i + 1}")
            blocoDaPagina.add(R.id.frameThumbDocs)
        }
        // Primeira página de cada bloco, para o clique na miniatura saltar até lá.
        paginaDoBloco.clear()
        blocoDaPagina.forEachIndexed { i, id -> paginaDoBloco.putIfAbsent(id, i) }

        // Carrossel de IMPRESSOS: documentos escaneados (NÃO entram no PDF)
        val docsLista = sim.documentos

        // Tags com contagem quando há mais de uma foto.
        //
        // A contagem é das fotos DESTA miniatura — posicionamentos mais
        // acessórios — e não de `carrossel`, que é a lista única e inclui
        // rosto, etiqueta e impressos. Com `carrossel.size` a tag dizia
        // "Posicionamento (7)" numa simulação com três posicionamentos.
        //
        // Mesma causa do bloco logo abaixo: quando os três carrosséis viraram
        // uma lista só, `carrossel` deixou de significar "fotos de
        // posicionamento". A IMAGEM da miniatura foi corrigida na época; a
        // contagem, que estava duas linhas acima, passou despercebida.
        val qtdPosic = sim.posicionamentos.size + sim.acessoriosLista.size
        findViewById<TextView>(R.id.txtTagPosic).text =
            getString(R.string.cat_positioning) +
                (if (qtdPosic > 1) " ($qtdPosic)" else "")
        findViewById<TextView>(R.id.txtTagDocs).text =
            getString(R.string.docs_viewer_label) +
                (if (docsLista.size > 1) " (${docsLista.size})" else "")

        // Miniatura Posic.&Acess. = primeira foto DESSA categoria. Antes usava
        // carrossel.firstOrNull(), que passou a ser a etiqueta quando o
        // carrossel virou lista única — a miniatura mostrava a foto errada.
        val primeiraCarrossel = (sim.posicionamentos.firstOrNull()
            ?: sim.acessoriosLista.firstOrNull())?.arquivoLocal
        if (primeiraCarrossel != null) {
            imgPosic.setImageBitmap(BitmapFactory.decodeFile(primeiraCarrossel.absolutePath, opt))
        } else {
            imgPosic.setImageResource(R.drawable.bg_sem_foto)
        }
        imgPosic.setOnClickListener { irParaBloco(R.id.frameThumbPosic) }
        findViewById<View>(R.id.frameThumbPosic).setOnClickListener { imgPosic.performClick() }

        // Miniatura IMPRESSOS: só aparece se houver documentos escaneados
        if (docsLista.isNotEmpty()) {
            frameDocs.visibility = View.VISIBLE
            imgDocs.setImageBitmap(
                BitmapFactory.decodeFile(docsLista.first().arquivoLocal.absolutePath, opt))
            imgDocs.setOnClickListener { irParaBloco(R.id.frameThumbDocs) }
            findViewById<View>(R.id.frameThumbDocs).setOnClickListener { imgDocs.performClick() }
        } else {
            frameDocs.visibility = View.GONE
            imgDocs.setOnClickListener(null)
        }

        // Callback único de página: usa a lista de rótulos ATUAL (principal ou impressos)
        if (!callbackRegistrado) {
            callbackRegistrado = true
            // Puxar para a direita na PRIMEIRA página (antes da etiqueta/rosto)
            // devolve o visor ao RESUMO — a "landing page" do carrossel.
            viewPagerCarrossel.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                private var arrastando = false
                override fun onPageScrollStateChanged(state: Int) {
                    if (state == ViewPager2.SCROLL_STATE_DRAGGING) arrastando = true
                    else if (state == ViewPager2.SCROLL_STATE_IDLE) arrastando = false
                }
                override fun onPageScrolled(position: Int, offset: Float, offsetPx: Int) {
                    if (arrastando && position == 0 && offsetPx == 0 &&
                        viewPagerCarrossel.visibility == View.VISIBLE) {
                        simulacaoAtual?.let { arrastando = false; mostrarResumo(it) }
                    }
                }
                override fun onPageSelected(position: Int) {
                    paginaCarrossel = position
                    // Realce acompanha o bloco a que a página pertence.
                    blocoDaPagina.getOrNull(position)?.let { marcarBlocoSelecionado(it) }
                    if (viewPagerCarrossel.visibility == View.VISIBLE) {
                        txtViewerPaciente.text = montarIdentificacao()
                            ?: getString(R.string.cat_positioning)
                    }
                }
            })
        }

        findViewById<View>(R.id.frameThumbResumo).setOnClickListener { mostrarResumo(sim) }

        // Restaura o bloco/página de antes da rotação; na primeira abertura o
        // padrão é o RESUMO (landing page do carrossel).
        fotosUnificadas = carrossel
        rotulosUnificados = rotulosCarrossel
        if (blocoAtual == BLOCO_CARROSSEL && carrossel.isNotEmpty()) {
            aplicarCarrossel(carrossel, rotulosCarrossel)
            val pag = paginaCarrossel.coerceIn(0, carrossel.size - 1)
            viewPagerCarrossel.setCurrentItem(pag, false)
            blocoDaPagina.getOrNull(pag)?.let { marcarBlocoSelecionado(it) }
        } else {
            mostrarResumo(sim)
        }
    }

    /**
     * RESUMO — conferência à beira do acelerador (design Claude Design).
     * Rail de identificação + rosto grande com miniaturas empilhadas e as
     * observações abaixo. Abre por padrão ao entrar no carrossel.
     */
    private fun mostrarResumo(sim: TreatmentPhotoFetcher.Simulacao) {
        blocoAtual = BLOCO_RESUMO
        atualizarPainelSpeech()
        val painel = findViewById<View>(R.id.layoutPvResumo)
        viewPagerCarrossel.visibility = View.GONE
        imgVisorUnico.visibility = View.GONE
        painel.visibility = View.VISIBLE
        ajustarOrientacaoResumo()
        marcarBlocoSelecionado(R.id.frameThumbResumo)

        val dados = cadastroDestePaciente()
        findViewById<TextView>(R.id.txtResumoNome).text = nomePaciente.uppercase()
        val ids = mutableListOf<String>()
        (prontuario.takeIf { it.isNotBlank() } ?: dados?.prontuario)
            ?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
        nascimentoConfirmado.ifBlank { dados?.nascimento.orEmpty() }.takeIf { it.isNotBlank() }?.let { ids.add(it) }
        ids.add(getString(R.string.resumo_sim_numero, sim.numeroSimulacao))
        findViewById<TextView>(R.id.txtResumoIds).text = ids.joinToString(" · ")

        // ---- Rosto em destaque: toque abre o carrossel na página dele ----
        val opt = BitmapFactory.Options().apply { inSampleSize = 2 }
        val imgR = findViewById<android.widget.ImageView>(R.id.imgResumoRosto)
        val rosto = sim.rosto?.arquivoLocal?.takeIf { it.exists() }
        if (rosto != null) {
            imgR.setImageBitmap(BitmapFactory.decodeFile(rosto.absolutePath, opt))
            imgR.setOnClickListener { irParaBloco(R.id.frameThumbRosto) }
        } else {
            imgR.setImageResource(R.drawable.bg_sem_foto)
            imgR.setOnClickListener(null)
        }
        montarMiniaturas(sim, opt)
        // A identificação já aparece no rail à esquerda; repeti-la na barra
        // inferior era redundante. No RESUMO a barra passa a mostrar a
        // observação (preenchida quando a leitura do Time-Out terminar).
        txtViewerPaciente.text = ""

        // Leitura em IO (varre pastas) e só então preenche a tela. Feita na
        // thread principal, travava o carrossel; e sem plano B, quando o
        // Time-Out não era encontrado o resumo saía todo "não informado".
        CoroutineScope(Dispatchers.Main).launch {
            val (reg, obs) = withContext(Dispatchers.IO) { lerTimeOutEObs(sim) }
            if (simulacaoAtual === sim && !isDestroyed) preencherResumoTimeOut(reg, obs, dados)
        }
    }

    /** Lê Time-Out + observações da simulação (IO). */
    private fun lerTimeOutEObs(sim: TreatmentPhotoFetcher.Simulacao):
            Pair<com.radioterapia.ai.util.TimeOutStore.Registro?, String> {
        if (menuConfirmado) {
            // O rótulo da pasta remota não autoriza a leitura de registros locais.
            val pasta = runCatching {
                val pastas = com.radioterapia.ai.util.StorageLocal.photos(this)
                    .listFiles { f -> f.isDirectory }?.toList().orEmpty()
                val candidatas = pastas.map {
                    com.radioterapia.ai.sync.PastaPacienteSmb.Candidata(it.name,
                        it.canonicalFile == it.absoluteFile)
                }
                val aceitas = TreatmentPhotoFetcher.pastasConfirmadas(nomePaciente, prontuario, candidatas)
                pastas.singleOrNull { it.name == sim.nomePastaCompleto && it.name in aceitas }
            }.getOrNull() ?: return null to ""
            return runCatching { com.radioterapia.ai.util.TimeOutStore.ler(pasta, sim.numeroSimulacao) }.getOrNull() to
                runCatching { com.radioterapia.ai.util.ObsStore.ler(pasta, sim.numeroSimulacao) }.getOrDefault("")
        }
        // GUARDA: sem a pasta exata, o resolvedor desempata por uma regra mais
        // fraca e pode cair na pasta de uma homônima, cujos alertas (alergia,
        // queda, contato) apareceriam no resumo deste paciente. Só vale a pasta
        // que a regra de escolha aceita; senão fica o plano B, a pasta das fotos.
        val pasta = try {
            com.radioterapia.ai.util.StorageLocal.resolverPastaSim(
                this, nomePaciente, sim.numeroSimulacao, sim.nomePastaCompleto, prontuario)
                .takeIf { p ->
                    !p.exists() || TreatmentPhotoFetcher.pastaDeRegistrosServe(
                        p.name, sim.nomePastaCompleto,
                        com.radioterapia.ai.util.StorageLocal.photos(this)
                            .listFiles { f -> f.isDirectory }?.map { it.name }.orEmpty(),
                        nomePaciente, prontuario,
                        prontuario.isBlank() && patientCache.temHomonimos(nomePaciente))
                }
        } catch (_: Exception) { null }
        var reg = try {
            pasta?.let { com.radioterapia.ai.util.TimeOutStore.ler(it, sim.numeroSimulacao) }
        } catch (_: Exception) { null }
        var obs = try {
            pasta?.let { com.radioterapia.ai.util.ObsStore.ler(it, sim.numeroSimulacao) } ?: ""
        } catch (_: Exception) { "" }

        // Plano B: se a pasta resolvida não tinha os registros (nome no servidor
        // diferente do local, pasta renomeada), tenta a pasta REAL das fotos —
        // é onde o Time-Out e as observações foram gravados de fato.
        if (reg == null || obs.isBlank()) {
            val pastaFoto = sim.rosto?.arquivoLocal?.parentFile
                ?: sim.posicionamentos.firstOrNull()?.arquivoLocal?.parentFile
                ?: sim.etiqueta?.arquivoLocal?.parentFile
            if (pastaFoto != null && pastaFoto.absolutePath != pasta?.absolutePath) {
                if (reg == null) reg = try {
                    com.radioterapia.ai.util.TimeOutStore.ler(pastaFoto, sim.numeroSimulacao)
                } catch (_: Exception) { null }
                if (obs.isBlank()) obs = try {
                    com.radioterapia.ai.util.ObsStore.ler(pastaFoto, sim.numeroSimulacao)
                } catch (_: Exception) { "" }
            }
        }
        return reg to obs
    }

    /**
     * Preenche alertas, equipamento, sítio, médico e observações. Quando o
     * Time-Out não traz médico ou equipamento, cai para o CADASTRO do paciente
     * — que guarda os habituais — em vez de exibir "não informado".
     */
    private fun preencherResumoTimeOut(
        reg: com.radioterapia.ai.util.TimeOutStore.Registro?,
        obs: String,
        dados: com.radioterapia.ai.patient.PatientCache.DadosPaciente?
    ) {
        val boxObs = findViewById<View>(R.id.boxResumoObs)
        if (obs.isBlank()) {
            boxObs.visibility = View.GONE
            txtViewerPaciente.text = ""
        } else {
            findViewById<TextView>(R.id.txtResumoObs).text = obs
            boxObs.visibility = View.VISIBLE
            // Barra inferior do RESUMO: observação em vez da identificação.
            txtViewerPaciente.text = getString(R.string.resumo_obs_tag) + ": " + obs
        }

        // ---- Pílulas de alerta (mesmas cores da ficha de Time-Out) ----
        val box = findViewById<android.widget.LinearLayout>(R.id.boxResumoAlertas)
        box.removeAllViews()
        val pilula = com.radioterapia.ai.ui.PilulaAlerta
        if (reg?.precaucaoContato == true)
            box.addView(pilula.criar(this, getString(R.string.resumo_alerta_contato),
                R.drawable.pill_alert_orange, 0xFFFFFFFF.toInt()))
        if (reg?.alergia == "SIM")
            box.addView(pilula.criar(this, getString(R.string.resumo_alerta_alergia),
                R.drawable.pill_alert_red, 0xFFFFFFFF.toInt()))
        if (reg?.riscoQueda == true)
            box.addView(pilula.criar(this, getString(R.string.resumo_alerta_queda),
                R.drawable.pill_alert_yellow, 0xFF1A1A1A.toInt()))

        val naoInf = getString(R.string.resumo_sem_dados)
        findViewById<TextView>(R.id.txtResumoEquip).text =
            reg?.equipamento?.takeIf { it.isNotBlank() }
                ?: dados?.equipamento?.takeIf { it.isNotBlank() } ?: naoInf
        findViewById<TextView>(R.id.txtResumoSitio).text =
            reg?.sitio?.takeIf { it.isNotBlank() } ?: naoInf
        findViewById<TextView>(R.id.txtResumoMedico).text =
            reg?.medico?.takeIf { it.isNotBlank() }
                ?: dados?.medicoAssistente?.takeIf { it.isNotBlank() } ?: naoInf

    }

    /**
     * Pilha de miniaturas ao lado do rosto: posicionamentos + acessórios.
     * Até 4 aparecem; havendo mais, a última casa vira "+N mais…" e abre o
     * carrossel completo. Sem contorno de seleção (só a barra inferior tem).
     */
    private fun montarMiniaturas(sim: TreatmentPhotoFetcher.Simulacao,
                                 opt: BitmapFactory.Options) {
        val stack = findViewById<android.widget.LinearLayout>(R.id.stackResumoMiniaturas)
        stack.removeAllViews()
        val fotos = mutableListOf<TreatmentPhotoFetcher.FotoInfo>()
        fotos.addAll(sim.posicionamentos); fotos.addAll(sim.acessoriosLista)
        if (fotos.isEmpty()) { stack.visibility = View.GONE; return }
        stack.visibility = View.VISIBLE

        val rotulos = mutableListOf<String>()
        // TAG DE RECURSO, em caixa alta pela propria string quando o idioma tem
        // caixa. "POSIC." e "ACESSÓRIO" eram literais em portugues, visiveis em
        // toda abertura de paciente, em qualquer idioma.
        val tagPos = getString(R.string.cat_positioning).uppercase()
        val tagAce = getString(R.string.cat_accessories).uppercase()
        sim.posicionamentos.forEachIndexed { i, _ -> rotulos.add("$tagPos ${i + 1}") }
        sim.acessoriosLista.forEachIndexed { i, _ ->
            rotulos.add(if (sim.acessoriosLista.size > 1) "$tagAce ${i + 1}" else tagAce) }

        val cabem = if (fotos.size <= 4) fotos.size else 3
        for (i in 0 until cabem) {
            val fl = android.widget.FrameLayout(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dpPx(87)
                ).apply { bottomMargin = dpPx(6) }
                setBackgroundColor(0xFF0B132C.toInt())
            }
            fl.addView(android.widget.ImageView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                setImageBitmap(BitmapFactory.decodeFile(
                    fotos[i].arquivoLocal.absolutePath, opt))
            })
            fl.addView(TextView(this).apply {
                text = rotulos.getOrNull(i) ?: ""
                textSize = 10f
                setTextColor(0xFFFFFFFF.toInt())
                letterSpacing = 0.08f
                setBackgroundResource(R.drawable.bg_tag_foto)
                setPadding(dpPx(6), dpPx(3), dpPx(6), dpPx(3))
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM or android.view.Gravity.START)
            })
            val idx = i
            fl.setOnClickListener { abrirCarrosselNaPosicao(idx) }
            stack.addView(fl)
        }
        if (fotos.size > 4) {
            stack.addView(TextView(this).apply {
                text = getString(R.string.resumo_mais, fotos.size - 3)
                textSize = 14f
                gravity = android.view.Gravity.CENTER
                setTextColor(0xFFB8C5D6.toInt())
                setBackgroundColor(0xFF0B132C.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dpPx(87))
                setOnClickListener { abrirCarrosselNaPosicao(3) }
            })
        }
    }

    /** Abre o carrossel único já na foto de posicionamento tocada no resumo. */
    private fun abrirCarrosselNaPosicao(pos: Int) {
        val base = paginaDoBloco[R.id.frameThumbPosic] ?: 0
        irParaPagina(base + pos)
    }

    /** Salta para a primeira página do bloco pedido. */
    private fun irParaBloco(idBloco: Int) {
        irParaPagina(paginaDoBloco[idBloco] ?: return)
    }

    /** Mostra o carrossel único na página indicada. */
    private fun irParaPagina(pagina: Int) {
        if (fotosUnificadas.isEmpty()) return
        if (viewPagerCarrossel.visibility != View.VISIBLE)
            aplicarCarrossel(fotosUnificadas, rotulosUnificados)
        val alvo = pagina.coerceIn(0, fotosUnificadas.size - 1)
        viewPagerCarrossel.setCurrentItem(alvo, false)
        blocoDaPagina.getOrNull(alvo)?.let { marcarBlocoSelecionado(it) }
    }

    /**
     * Rail ao lado no tablet deitado; empilhado no celular em pé. Uma fonte
     * única de layout para as duas orientações (sem layout-land paralelo).
     */
    private fun ajustarOrientacaoResumo() {
        val deitado = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val cont = findViewById<android.widget.LinearLayout>(R.id.layoutPvResumo)
        val rail = findViewById<View>(R.id.scrollResumoRail)
        val fotos = findViewById<View>(R.id.boxResumoFotos)
        if (deitado) {
            cont.orientation = android.widget.LinearLayout.HORIZONTAL
            rail.layoutParams = android.widget.LinearLayout.LayoutParams(
                dpPx(264), android.widget.LinearLayout.LayoutParams.MATCH_PARENT)
            fotos.layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        } else {
            cont.orientation = android.widget.LinearLayout.VERTICAL
            rail.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
            fotos.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
    }

    /**
     * Realce do bloco ativo. O contorno vai no FOREGROUND: como background ele
     * ficava atrás da miniatura (que ocupa todo o frame) e não aparecia — por
     * isso só o bloco Resumo, cujo ícone é pequeno, parecia funcionar.
     */
    private fun marcarBlocoSelecionado(idSelecionado: Int) {
        for (id in intArrayOf(R.id.frameThumbResumo, R.id.frameThumbRosto,
                              R.id.frameThumbEtiqueta, R.id.frameThumbPosic,
                              R.id.frameThumbDocs)) {
            val v = findViewById<android.widget.FrameLayout>(id) ?: continue
            v.setBackgroundResource(
                if (id == idSelecionado) R.drawable.bg_bloco_selecionado
                else R.drawable.bg_bloco_normal)
            v.foreground = if (id == idSelecionado)
                androidx.core.content.ContextCompat.getDrawable(
                    this, R.drawable.fg_bloco_selecionado) else null
        }
    }

    private fun dpPx(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** Troca o conteúdo do visor grande para a lista dada (principal ou impressos). */    /** Troca o conteúdo do visor grande para a lista dada (principal ou impressos). */
    private fun aplicarCarrossel(fotos: List<TreatmentPhotoFetcher.FotoInfo>, rotulos: List<String>) {
        findViewById<View>(R.id.layoutPvResumo).visibility = View.GONE
        blocoAtual = BLOCO_CARROSSEL
        atualizarPainelSpeech()
        rotulosAtuais = rotulos
        mostrarCarrossel()
        viewPagerCarrossel.adapter = CarrosselAdapter(fotos, rotulos)
        viewPagerCarrossel.setCurrentItem(0, false)
    }


    private fun mostrarCarrossel() {
        imgVisorUnico.visibility = View.GONE
        viewPagerCarrossel.visibility = View.VISIBLE
    }

    /** Texto de identificação do paciente para a faixa inferior (nome + prontuário). */
    private fun montarIdentificacao(): String {
        // Busca dados completos do cache (nascimento/prontuário) para a faixa inferior.
        //
        // COM O PRONTUÁRIO, e o campo `patientCache` que já existe.
        //
        // Sem o prontuário, obterDadosPaciente cai na heurística do "registro
        // mais completo" e pode devolver o HOMÔNIMO — justamente nesta faixa,
        // que existe para confirmar que a foto é do paciente certo. A
        // consequência é a data de nascimento da paciente errada. E o campo
        // existente evita construir um PatientCache novo — que relê e
        // reparseia o JSON inteiro do cadastro — a cada página virada do
        // carrossel.
        val dados = try { cadastroDestePaciente() } catch (_: Exception) { null }
        val idioma = com.radioterapia.ai.i18n.LocaleManager.obterIdiomaAtual(this)
        val nascRaw = nascimentoConfirmado.ifBlank { dados?.nascimento.orEmpty() }.takeIf { it.isNotBlank() }
        val nasc = nascRaw?.let { com.radioterapia.ai.util.DateUtils.formatarNascimento(it, idioma) }
        val pront = (prontuario.takeIf { it.isNotBlank() } ?: dados?.prontuario)?.takeIf { it.isNotBlank() }
        val partes = mutableListOf(nomePaciente)
        if (nasc != null) partes.add(nasc)
        if (pront != null) partes.add(pront)
        return partes.joinToString("  •  ")
    }

    /** Editar SÓ a simulação (Time-Out + observações) da simulação exibida. */
    private fun abrirEditarSimulacao() {
        val sim = simulacaoAtual ?: return
        val it = Intent(this, com.radioterapia.ai.ui.EditarSimulacaoActivity::class.java)
        it.putExtra(com.radioterapia.ai.ui.EditarSimulacaoActivity.EXTRA_NOME, nomePaciente)
        it.putExtra(com.radioterapia.ai.ui.EditarSimulacaoActivity.EXTRA_PRONTUARIO, prontuario)
        it.putExtra(com.radioterapia.ai.ui.EditarSimulacaoActivity.EXTRA_PASTA, sim.nomePastaCompleto)
        it.putExtra(com.radioterapia.ai.ui.EditarSimulacaoActivity.EXTRA_NUM_SIMULACAO, sim.numeroSimulacao)
        startActivity(it)
    }

    private fun abrirAdicionarFoto() {
        val sim = simulacaoAtual ?: return
        val intent = Intent(this, AddPhotoInTreatmentActivity::class.java)
        intent.putExtra(AddPhotoInTreatmentActivity.EXTRA_NOME, nomePaciente)
        intent.putExtra(AddPhotoInTreatmentActivity.EXTRA_PRONTUARIO, prontuario)
        intent.putExtra(AddPhotoInTreatmentActivity.EXTRA_PASTA, sim.nomePastaCompleto)
        intent.putExtra(AddPhotoInTreatmentActivity.EXTRA_NUM_SIMULACAO, sim.numeroSimulacao)
        intent.putExtra(AddPhotoInTreatmentActivity.EXTRA_EDITAR_FOTOS, true)
        startActivity(intent)
    }

    /** Abre o PDF atual da simulação no leitor padrão (via FileProvider). */
    /**
     * Popup de ações do paciente — agrupado por intenção (Documentos, Editar) e
     * com a ação destrutiva separada e em vermelho, nas cores do app.
     */
    private fun abrirPopupAcoes() {
        val view = layoutInflater.inflate(R.layout.dialog_acoes_paciente, null)
        val dlg = AlertDialog.Builder(this)
            .setTitle(nomePaciente)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .create()

        fun liga(id: Int, acao: () -> Unit) {
            view.findViewById<View>(id).setOnClickListener { dlg.dismiss(); acao() }
        }
        fun comPdf(acao: (java.io.File) -> Unit): () -> Unit = {
            pdfAtualCarrossel?.let(acao) ?: android.widget.Toast.makeText(
                this, R.string.pdf_not_found, android.widget.Toast.LENGTH_SHORT).show()
        }
        liga(R.id.popVerPdf, comPdf { abrirPdf(it) })
        // Pen-drive, pasta de impressão e compartilhar recebem uma CÓPIA com o
        // nome completo do paciente; a ficha guardada, com as iniciais, fica.
        liga(R.id.popImprimir, comPdf { escolherModoImpressao(it, nomeDeEntrega(it, nomePaciente)) })
        liga(R.id.popImprimirPaginas, comPdf { escolherPaginasEImprimir(it, nomeDeEntrega(it, nomePaciente)) })
        liga(R.id.popCompartilhar, comPdf { compartilharPdf(it) })
        liga(R.id.popExportarZip) { exportarSimulacaoZip() }
        liga(R.id.popEditarCadastro) {
            val it2 = Intent(this, com.radioterapia.ai.ui.EditarPacienteActivity::class.java)
            it2.putExtra(com.radioterapia.ai.ui.EditarPacienteActivity.EXTRA_NOME, nomePaciente)
            // Com o prontuário: só pelo nome, a edição abriria o cadastro de uma
            // homônima, e excluir ou migrar seguiria as pastas dela.
            it2.putExtra(com.radioterapia.ai.ui.EditarPacienteActivity.EXTRA_PRONTUARIO, prontuario)
            startActivity(it2)
        }
        liga(R.id.popEditarSimulacao) { abrirEditarSimulacao() }
        liga(R.id.popAddFotos) { abrirAdicionarFoto() }
        liga(R.id.popResimular) { resimularPaciente() }
        dlg.show()
    }

    /**
     * Exporta a simulação inteira num `.zip` e abre o diálogo do pen-drive.
     *
     * Fica aqui, no ⋮ do carrossel, junto de "Ver ficha", "Imprimir" e
     * "Compartilhar" — não no menu principal. Exportar é uma ação SOBRE a
     * simulação que está na tela, e o técnico já chegou aqui para olhá-la; um
     * item no menu principal exigiria escolher o paciente de novo.
     *
     * A compactação roda em IO e o diálogo do pen-drive só abre depois de o
     * arquivo existir: abrir antes mostraria "gravar" habilitado para um zip
     * que ainda não terminou de ser escrito.
     */
    private fun exportarSimulacaoZip() {
        val sim = simulacaoAtual ?: return
        val aviso = android.widget.Toast.makeText(
            this, R.string.export_zip_progress, android.widget.Toast.LENGTH_SHORT)
        aviso.show()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.radioterapia.ai.export.SimulacaoZipExporter.exportar(
                    this@PatientViewerActivity, nomePaciente, prontuario,
                    sim.nomePastaCompleto, sim.numeroSimulacao)
            }
            if (isFinishing || isDestroyed) return@launch
            aviso.cancel()
            val zip = res.arquivo
            if (!res.ok || zip == null) {
                android.widget.Toast.makeText(this@PatientViewerActivity,
                    if (res.qtdArquivos == 0) R.string.export_zip_empty else R.string.export_zip_fail,
                    android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            android.widget.Toast.makeText(this@PatientViewerActivity,
                getString(R.string.export_zip_ok, zip.name),
                android.widget.Toast.LENGTH_SHORT).show()
            // Mesmo diálogo animado do cabo OTG usado pela impressão em pen-drive.
            abrirDialogoPenDrive(listOf(zip))
        }
    }

    /**
     * Compartilha o PDF via chooser do Android (WhatsApp, Gmail, Drive, etc.),
     * numa cópia com o nome completo do paciente: o anexo sai do tablet sem a
     * pasta que identifica a ficha guardada.
     */
    private fun compartilharPdf(pdf: java.io.File) {
        compartilharComoEntrega(pdf, nomeDeEntrega(pdf, nomePaciente))
    }

    private fun abrirPdf(pdf: java.io.File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "${applicationContext.packageName}.fileprovider", pdf)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.hc_pdf_open_fail), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Resimular: inicia uma simulação nova (do zero) para o paciente existente,
     * abrindo o fluxo de captura da simulação (MainActivity) com os dados do paciente
     * já preenchidos. Atende ao fluxo "Sim" sem precisar de tela separada.
     */
    private fun resimularPaciente() {
        if (menuConfirmado && patientCache.temConflitoNaChaveDeSimulacao(nomePaciente, prontuario)) {
            mostrarDialogPintado(AlertDialog.Builder(this).setMessage(R.string.patient_simulation_conflict)
                .setPositiveButton(R.string.ok, null))
            return
        }
        // O nascimento vai junto, lido do cadastro pela chave nome + prontuário
        // e aceito só quando o registro é deste paciente. Sem ele, a captura
        // completaria do cadastro por conta própria.
        val nascimento = nascimentoConfirmado.ifBlank {
            try { cadastroDestePaciente()?.nascimento.orEmpty() } catch (_: Exception) { "" }
        }
        val origem = intent
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra("paciente_reusar", nomePaciente)
            putExtra("prontuario_reusar", prontuario)
            putExtra("nascimento_reusar", nascimento)
            if (menuConfirmado) {
                putExtra(MainActivity.EXTRA_PACIENTE_CONFIRMADO, true)
                putExtra(MainActivity.EXTRA_ETIQUETA_CONFIRMADA,
                    origem.getStringExtra(MainActivity.EXTRA_ETIQUETA_CONFIRMADA))
                putExtra(MainActivity.EXTRA_TEXTO_ETIQUETA_CONFIRMADA,
                    origem.getStringExtra(MainActivity.EXTRA_TEXTO_ETIQUETA_CONFIRMADA))
            }
        }
        startActivity(intent)
    }

    /**
     * O registro do cadastro deste paciente, ou nenhum.
     *
     * Pela chave nome + prontuário, e só quando o prontuário do registro bate
     * (ver [TreatmentPhotoFetcher.cadastroServeAoPaciente]). Sem prontuário e
     * com homônimas não há registro que sirva: a tela mostra menos, e não o
     * nascimento de outra paciente na faixa que existe para conferir a
     * identidade.
     */
    private fun cadastroDestePaciente(): com.radioterapia.ai.patient.PatientCache.DadosPaciente? {
        if (menuConfirmado) return patientCache.dadosDaIdentidade(nomePaciente, prontuario)?.takeIf { d ->
            nascimentoConfirmado.isBlank() || d.nascimento.isBlank() ||
                com.radioterapia.ai.csv.CandidatosPaciente.nascimentoComparavel(d.nascimento) == nascimentoConfirmado
        }
        return patientCache.obterDadosPaciente(nomePaciente, prontuario)?.takeIf { d ->
            TreatmentPhotoFetcher.cadastroServeAoPaciente(prontuario, d.prontuario,
                prontuario.isBlank() && patientCache.temHomonimos(nomePaciente))
        }
    }

    companion object {
        /** Blocos do visor (preservados na rotação). */
        const val BLOCO_RESUMO = 0
        const val BLOCO_FOTO = 1
        const val BLOCO_CARROSSEL = 2
        private const val ST_BLOCO = "st_bloco"
        private const val ST_PAGINA = "st_pagina"

        const val EXTRA_NOME = "nome"
        const val EXTRA_PRONTUARIO = "prontuario"
        internal const val EXTRA_NASCIMENTO = "nascimento"
    }
}
