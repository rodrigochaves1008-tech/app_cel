"""
Recebedor das listas do app Consulta 300 (celular).

O celular manda 3 tipos de lista pelo Wi-Fi; aqui cada uma vira arquivo numa pasta:
  saida     -> listas\\saidas\\     (código + quantidade, como uma venda)
  preco     -> listas\\precos\\     (código + preço novo)
  cadastro  -> listas\\cadastros\\  (código novo + nome + preço)

Cada envio gera DOIS arquivos com o mesmo nome: .json (para a outra IA ler) e .csv (para abrir no Excel).
Não mexe no SysPDV nem no bot-compras: só grava arquivos nesta pasta.

Roda com o Python do Windows, só com a biblioteca padrão, na porta 5002, com prioridade baixa.
"""
import csv
import json
import os
import re
import sys
import threading
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORTA = 5002
CHAVE = "consulta300"                     # o app manda esta chave; evita lixo de outros aparelhos no Wi-Fi
PASTA = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "listas")
TIPOS = {"saida": "saidas", "preco": "precos", "cadastro": "cadastros"}
COLUNAS = {
    "saida": ["codigo", "procod", "descricao", "qtd", "fator", "valor_etiqueta", "lido_em"],
    "preco": ["codigo", "procod", "descricao", "preco_atual", "preco_novo", "lido_em"],
    "cadastro": ["acao", "codigo", "descricao", "preco", "codigo_base", "procod_base", "descricao_base", "fator", "lido_em",
                 "procod_atual", "descricao_atual", "fator_atual"],   # 30/11: colunas novas no FIM (não mexe nas antigas)
}
LOG = os.path.join(PASTA, "recebedor.log")
_trava = threading.Lock()


def registrar(msg):
    os.makedirs(PASTA, exist_ok=True)
    linha = f"{datetime.now():%Y-%m-%d %H:%M:%S} {msg}\n"
    try:
        if os.path.exists(LOG) and os.path.getsize(LOG) > 2_000_000:
            os.replace(LOG, LOG + ".antigo")
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(linha)
    except OSError:
        pass


def gravar(tipo, corpo, ip):
    """Grava a lista e devolve o nome do arquivo. Repetir o mesmo envio (mesmo id) não duplica."""
    itens = corpo.get("itens")
    if not isinstance(itens, list) or not itens:
        raise ValueError("lista vazia")
    ident = re.sub(r"[^A-Za-z0-9]", "", str(corpo.get("id", "")))[:40]
    if not ident:
        raise ValueError("envio sem id")
    pasta = os.path.join(PASTA, TIPOS[tipo])
    os.makedirs(pasta, exist_ok=True)
    with _trava:
        for nome in os.listdir(pasta):                       # já recebida (o celular reenviou): não duplica
            if nome.endswith(f"_{ident}.json"):
                return nome[:-5], True
        agora = datetime.now()
        base = f"{tipo}_{agora:%Y-%m-%d_%H-%M-%S}_{ident}"
        dados = {
            "tipo": tipo,
            "recebido_em": agora.strftime("%Y-%m-%d %H:%M:%S"),
            "criado_em": corpo.get("criado_em"),
            "aparelho": corpo.get("aparelho"),
            "ip": ip,
            "id": ident,
            "total_itens": len(itens),
            "itens": itens,
        }
        tmp = os.path.join(pasta, base + ".json.tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(dados, f, ensure_ascii=False, indent=2)
        with open(os.path.join(pasta, base + ".csv"), "w", encoding="utf-8-sig", newline="") as f:
            w = csv.writer(f, delimiter=";")
            w.writerow(COLUNAS[tipo])
            for it in itens:
                w.writerow([str(it.get(c, "") if it.get(c) is not None else "").replace(".", ",")
                            if c in ("qtd", "fator", "fator_atual", "valor_etiqueta", "preco_atual", "preco_novo", "preco")
                            else it.get(c, "") for c in COLUNAS[tipo]])
        os.replace(tmp, os.path.join(pasta, base + ".json"))   # o .json só aparece completo
    return base, False


class Tratador(BaseHTTPRequestHandler):
    server_version = "Recebedor300"

    def _responder(self, status, obj):
        corpo = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(corpo)))
        self.end_headers()
        self.wfile.write(corpo)

    def do_GET(self):
        if self.path.startswith("/saude"):
            return self._responder(200, {"ok": True, "pasta": PASTA})
        self._responder(404, {"erro": "não existe"})

    def do_POST(self):
        m = re.fullmatch(r"/lista/(saida|preco|cadastro)", self.path.split("?")[0])
        if not m:
            return self._responder(404, {"erro": "não existe"})
        if self.headers.get("X-Chave") != CHAVE:
            return self._responder(403, {"erro": "chave errada"})
        try:
            tam = int(self.headers.get("Content-Length") or 0)
            if not 0 < tam < 5_000_000:
                raise ValueError("tamanho inválido")
            corpo = json.loads(self.rfile.read(tam).decode("utf-8"))
            nome, repetida = gravar(m.group(1), corpo, self.client_address[0])
        except (ValueError, json.JSONDecodeError) as e:
            registrar(f"RECUSADA {m.group(1)} de {self.client_address[0]}: {e}")
            return self._responder(400, {"erro": str(e)})
        except OSError as e:
            registrar(f"ERRO ao gravar {m.group(1)}: {e}")
            return self._responder(500, {"erro": f"não consegui gravar: {e}"})
        registrar(f"{'REPETIDA' if repetida else 'RECEBIDA'} {nome} ({len(corpo['itens'])} itens) de {self.client_address[0]}")
        self._responder(200, {"ok": True, "arquivo": nome, "repetida": repetida})

    def log_message(self, *a):                     # sem barulho no console
        pass


def prioridade_baixa():
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.kernel32.SetPriorityClass(ctypes.windll.kernel32.GetCurrentProcess(), 0x00004000)
        except Exception:
            pass


if __name__ == "__main__":
    prioridade_baixa()
    for t in TIPOS.values():
        os.makedirs(os.path.join(PASTA, t), exist_ok=True)
    try:
        srv = ThreadingHTTPServer(("0.0.0.0", PORTA), Tratador)
    except OSError as e:
        registrar(f"não ligou na porta {PORTA} (já está ligado?): {e}")
        sys.exit(1)
    registrar(f"LIGADO na porta {PORTA}; listas em {PASTA}")
    srv.serve_forever()
