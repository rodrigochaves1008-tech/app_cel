package br.mercadinho.consulta

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * As 3 listas do app (saída, preços, cadastro). Ficam GUARDADAS no celular até o PC confirmar que recebeu:
 * fechar o app, acabar a bateria ou cair o Wi-Fi não perde nada.
 * Quem recebe no PC é o recebedor (pasta app cel\recebedor, porta 5002), que grava em app cel\listas\.
 */
class Listas(ctx: Context) {

    enum class Tipo(val chave: String, val titulo: String) {
        SAIDA("saida", "LISTA DE SAÍDA"),
        PRECO("preco", "MUDAR PREÇOS"),
        CADASTRO("cadastro", "CADASTRO DE PRODUTOS")
    }

    companion object {
        const val PORTA_RECEBEDOR = 5002
        const val CHAVE = "consulta300"
    }

    private val prefs = ctx.getSharedPreferences("listas", Context.MODE_PRIVATE)
    private val quando = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale("pt", "BR"))

    fun itens(t: Tipo): JSONArray = try { JSONArray(prefs.getString("itens_${t.chave}", "[]")) } catch (e: Exception) { JSONArray() }

    private fun salvar(t: Tipo, a: JSONArray) = prefs.edit().putString("itens_${t.chave}", a.toString()).apply()

    /** id do envio = "impressão digital" do conteúdo: reenviar a MESMA lista (ex.: o Wi-Fi caiu no meio)
     *  não duplica no PC; se a lista mudou, é outro envio */
    private fun idEnvio(a: JSONArray): String {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(a.toString().toByteArray(Charsets.UTF_8))
        return h.take(8).joinToString("") { "%02x".format(it) }
    }

    fun agora(): String = quando.format(Date())

    /** acha o índice do item com este código (para somar/trocar); etiqueta da balança nunca junta */
    fun indice(t: Tipo, codigo: String): Int {
        val a = itens(t)
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("codigo") == codigo && o.isNull("valor_etiqueta")) return i
        }
        return -1
    }

    /** põe no topo da lista; se já existe o mesmo código, troca o antigo pelo novo */
    fun por(t: Tipo, item: JSONObject) {
        val a = itens(t)
        val i = if (item.isNull("valor_etiqueta") || !item.has("valor_etiqueta")) indice(t, item.optString("codigo")) else -1
        val nova = JSONArray().put(item)
        for (j in 0 until a.length()) if (j != i) nova.put(a.getJSONObject(j))
        salvar(t, nova)
    }

    fun tirar(t: Tipo, pos: Int) {
        val a = itens(t)
        val nova = JSONArray()
        for (j in 0 until a.length()) if (j != pos) nova.put(a.getJSONObject(j))
        salvar(t, nova)
    }

    /** manda ao PC. Devolve null se deu certo (e limpa a lista) ou o motivo de não ter ido. Rodar fora da tela. */
    fun enviar(t: Tipo, servidor: String): String? {
        val a = itens(t)
        if (a.length() == 0) return "A lista está vazia."
        val host = try { URL(servidor).host } catch (e: Exception) { return "Endereço do servidor inválido." }
        val corpo = JSONObject()
            .put("id", idEnvio(a))
            .put("criado_em", agora())
            .put("aparelho", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("itens", a)
            .toString().toByteArray(Charsets.UTF_8)
        return try {
            val con = URL("http://$host:$PORTA_RECEBEDOR/lista/${t.chave}").openConnection() as HttpURLConnection
            con.requestMethod = "POST"
            con.doOutput = true
            con.connectTimeout = 3000
            con.readTimeout = 8000
            con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            con.setRequestProperty("X-Chave", CHAVE)
            con.outputStream.use { it.write(corpo) }
            val st = con.responseCode
            val resp = (if (st < 400) con.inputStream else con.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            con.disconnect()
            if (st == 200) {
                // só limpa o que foi enviado (se algo entrou enquanto enviava, fica)
                val agoraLista = itens(t)
                val sobra = JSONArray()
                for (j in 0 until agoraLista.length()) {
                    val o = agoraLista.getJSONObject(j)
                    var enviado = false
                    for (k in 0 until a.length()) if (a.getJSONObject(k).toString() == o.toString()) { enviado = true; break }
                    if (!enviado) sobra.put(o)
                }
                salvar(t, sobra)
                null
            } else {
                val msg = try { JSONObject(resp).optString("erro") } catch (e: Exception) { "" }
                "O PC recusou (${st}): ${msg.ifEmpty { "erro" }}"
            }
        } catch (e: Exception) {
            "Sem conexão com o recebedor do PC (${e.javaClass.simpleName})."
        }
    }
}
