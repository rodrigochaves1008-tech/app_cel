package br.mercadinho.consulta

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

/**
 * Cópia do catálogo guardada NO CELULAR (vem do /api/dados que o servidor já tem).
 * Só é usada quando o PC não responde (Wi-Fi caiu): a consulta normal é sempre ao vivo.
 */
class Catalogo(ctx: Context) {

    class Item(
        val nome: String, val preco: Double?, val precoSistema: Double?, val custo: Double?, val medio: Double?,
        val estoque: Double?, val unidade: String, val pesavel: Boolean, val venda: Double?,
        val interno: String, val ean: String, val busca: String
    )

    private val arquivo = File(ctx.filesDir, "catalogo.json")
    @Volatile var porCodigo: Map<String, Item> = emptyMap(); private set
    @Volatile var itens: List<Item> = emptyList(); private set
    @Volatile var geradoEm: String = ""; private set

    val vazio get() = itens.isEmpty()
    /** quando o arquivo foi baixado (ms) — 0 se nunca */
    val baixadoEm get() = if (arquivo.exists()) arquivo.lastModified() else 0L

    fun carregarDoCelular() {
        if (arquivo.exists()) try { ler(arquivo) } catch (e: Exception) { }
    }

    /** baixa do PC para um arquivo novo e só troca o antigo se deu tudo certo */
    fun baixar(base: String): Boolean {
        val novo = File(arquivo.parentFile, "catalogo.novo")
        return try {
            val con = URL("$base/api/dados").openConnection() as HttpURLConnection
            con.connectTimeout = 3000
            con.readTimeout = 30000
            if (con.responseCode != 200) { con.disconnect(); return false }
            con.inputStream.use { ent -> novo.outputStream().use { ent.copyTo(it) } }
            con.disconnect()
            ler(novo)
            novo.renameTo(arquivo) || run { novo.copyTo(arquivo, true); novo.delete(); true }
        } catch (e: Exception) {
            novo.delete(); false
        }
    }

    /** o PC disse que o catálogo dele é o mesmo: conta como cópia em dia (não baixa os 5 MB de novo) */
    fun marcarConferida() { if (arquivo.exists()) arquivo.setLastModified(System.currentTimeMillis()) }

    fun achar(codigo: String): Item? = porCodigo[codigo.trimStart('0')]

    /** busca por nome sem internet: todas as palavras, sem acento */
    fun buscar(texto: String, max: Int = 30): List<Item> {
        val termos = semAcento(texto).split(' ').filter { it.isNotBlank() }
        if (termos.isEmpty()) return emptyList()
        return itens.asSequence().filter { i -> termos.all { i.busca.contains(it) } }.take(max).toList()
    }

    /** no mesmo formato da consulta 300/ do servidor, para a tela mostrar igual */
    fun comoConsulta(i: Item, codigo: String): JSONObject = JSONObject().apply {
        put("descricao", i.nome)
        put("codigo", codigo)
        put("procod", i.interno)
        put("unidade", i.unidade)
        put("pesavel", i.pesavel)
        put("preco", i.preco ?: JSONObject.NULL)
        if (i.precoSistema != null && i.preco != null && Math.abs(i.precoSistema - i.preco) > 0.001) put("preco_sistema", i.precoSistema)
        put("custo_reposicao", i.custo ?: JSONObject.NULL)
        put("custo_medio", i.medio ?: JSONObject.NULL)
        put("estoque", i.estoque ?: JSONObject.NULL)
        put("venda_media_mensal", i.venda ?: JSONObject.NULL)
        put("fator", 1)
        put("valor_etiqueta", JSONObject.NULL)
    }

    private fun ler(f: File) {
        val mapa = HashMap<String, Item>(40000)
        val lista = ArrayList<Item>(16000)
        var gerado = ""
        JsonReader(f.bufferedReader(Charsets.UTF_8)).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "gerado_em" -> gerado = texto(r)
                    "produtos" -> {
                        r.beginArray()
                        while (r.hasNext()) {
                            val (item, eans) = produto(r)
                            lista += item
                            mapa[item.interno] = item                       // código interno digitado também acha
                            for (e in eans) mapa[e.trimStart('0')] = item
                        }
                        r.endArray()
                    }
                    else -> r.skipValue()
                }
            }
            r.endObject()
        }
        if (lista.isEmpty()) throw IllegalStateException("catálogo vazio")
        porCodigo = mapa; itens = lista; geradoEm = gerado
    }

    private fun produto(r: JsonReader): Pair<Item, List<String>> {
        var nome = ""; var preco: Double? = null; var sistema: Double? = null; var custo: Double? = null
        var medio: Double? = null; var estoque: Double? = null; var un = "UN"; var pes = false; var venda: Double? = null
        var interno = ""; var ean = ""; val eans = ArrayList<String>(2)
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "nome" -> nome = texto(r)
                "preco_venda" -> preco = numero(r)
                "preco_sistema" -> sistema = numero(r)
                "custo_reposicao" -> custo = numero(r)
                "custo_medio" -> medio = numero(r)
                "estoque" -> estoque = numero(r)
                "unidade" -> un = texto(r).ifEmpty { "UN" }
                "pesavel" -> pes = if (r.peek() == JsonToken.BOOLEAN) r.nextBoolean() else { r.skipValue(); false }
                "venda_media_mensal" -> venda = numero(r)
                "id_interno" -> interno = texto(r).trimStart('0')
                "ean" -> ean = texto(r)
                "eans" -> { r.beginArray(); while (r.hasNext()) texto(r).takeIf { it.isNotEmpty() }?.let { eans += it }; r.endArray() }
                else -> r.skipValue()
            }
        }
        r.endObject()
        return Item(nome, preco, sistema, custo, medio, estoque, un, pes, venda, interno,
            ean.ifEmpty { eans.firstOrNull() ?: interno }, semAcento(nome)) to eans
    }

    private fun texto(r: JsonReader): String =
        if (r.peek() == JsonToken.NULL) { r.nextNull(); "" } else r.nextString()

    private fun numero(r: JsonReader): Double? =
        if (r.peek() == JsonToken.NULL) { r.nextNull(); null } else try { r.nextDouble() } catch (e: Exception) { r.skipValue(); null }

    companion object {
        fun semAcento(s: String): String =
            Normalizer.normalize(s.uppercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
    }
}
