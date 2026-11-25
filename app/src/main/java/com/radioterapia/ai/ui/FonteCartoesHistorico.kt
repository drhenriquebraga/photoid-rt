package com.radioterapia.ai.ui

import com.radioterapia.ai.patient.PatientCache
import java.io.File

interface FonteCartoesHistorico {
    suspend fun carregar(p: PatientCache.DadosPaciente): DetalhesCartaoHistorico
}

data class DetalhesCartaoHistorico(val foto: File?, val equipamento: String, val sitio: String)
