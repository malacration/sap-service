"""PIX recebido: notas anteriores do pedido e fila de boletos do adiantamento, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import sqlite3
import unittest

from test_pix_saldo_pedido_sql import SQL as SALDO, TABELAS

RAIZ = __import__('pathlib').Path(__file__).resolve().parents[2] / 'main/resources/odbc'
NOTAS = (RAIZ / 'pix-notas-do-pedido.sql').read_text()
BOLETOS = (RAIZ / 'pix-boletos-adiantamento-pendentes.sql').read_text()


def banco(tabelas):
    db = sqlite3.connect(':memory:')
    db.row_factory = sqlite3.Row
    db.create_function('LEAST', 2, lambda *v: None if None in v else min(v))
    db.create_function('GREATEST', 2, lambda *v: None if None in v else max(v))
    db.create_function('FLOOR', 1, lambda v: None if v is None else float(int(round(v, 6))))
    for tabela, colunas in tabelas.items():
        db.execute(f'CREATE TABLE "{tabela}" ({colunas})')
    return db


class NotasDoPedidoTest(unittest.TestCase):
    def pedido(self, status='O', aberto=20.0):
        """Pedido de 100: 80 na nota 321, o resto ainda por faturar; adiantamento de 100 pago por PIX."""
        db = banco({**TABELAS, 'INV1': 'DocEntry, BaseType, BaseEntry, BaseLine', 'DLN1': 'DocEntry, LineNum, BaseType, BaseEntry',
                    'OINV': 'DocEntry, DocNum, DocTotal, PaidToDate, CANCELED'})
        db.execute("INSERT INTO ORDR VALUES (1, 100.0, 0, 'C1', 2, ?, 'N', NULL, NULL)", (status,))
        db.execute("INSERT INTO ORDR VALUES (2, 100.0, 0, 'C1', 2, 'O', 'N', NULL, NULL)")
        db.execute("INSERT INTO RDR1 VALUES (1, 80.0, 8.0, 0.0, 'C')")
        db.execute("INSERT INTO RDR1 VALUES (1, 20.0, 2.0, ?, ?)", (aberto / 10, 'O' if status == 'O' else 'C'))
        db.execute("INSERT INTO ODPI VALUES (9, 1, 17, 100.0, 0.0, 0.0, 'O', 'N')")
        return db

    def nota(self, db, entry, base, tipo=17, cancelada='N', pago=0.0):
        db.execute('INSERT INTO OINV VALUES (?,?,80.0,?,?)', (entry, entry + 300, pago, cancelada))
        db.executemany('INSERT INTO INV1 VALUES (?,?,?,?)', [(entry, tipo, base, 0), (entry, tipo, base, 1)])

    def notas(self, db):
        return [tuple(r) for r in db.execute(NOTAS, {'pedido': 1})]

    def test_pedido_aberto_mostra_a_nota_direta_e_a_da_entrega(self):
        db = self.pedido()
        self.assertEqual([], self.notas(db))
        self.nota(db, 21, 1)
        db.execute('INSERT INTO DLN1 VALUES (50, 0, 17, 1)')
        self.nota(db, 22, 50, tipo=15, pago=80.0)
        self.nota(db, 23, 1, cancelada='Y')
        self.nota(db, 24, 2)
        self.nota(db, 25, 1, tipo=13)
        self.assertEqual([(321, 0, 80.0), (322, 0, 0.0)], self.notas(db))

    def test_pedido_encerrado_vem_marcado(self):
        db = self.pedido(status='C')
        self.nota(db, 21, 1)
        self.assertEqual([(321, 1, 80.0)], self.notas(db))

    def sobra(self, db):
        linha = db.execute(SALDO, {'pedido': 1}).fetchone()
        return round(linha['ValorComprometido'] - linha['ValorEmAberto'], 2)

    def test_sobra_do_adiantamento_depois_do_que_falta_faturar(self):
        db = self.pedido()
        self.nota(db, 21, 1)
        self.assertEqual(80, self.sobra(db))
        db.execute('UPDATE ODPI SET DocTotal = 20.0')
        self.assertEqual(0, self.sobra(db))


class BoletosPendentesTest(unittest.TestCase):
    def fila(self, *situacoes, pago=100.0, avisado=False):
        db = banco({'ORCT': 'DocEntry, Canceled, Comments', 'RCT2': 'DocNum, InvType, DocEntry, InstId',
                    'ODPI': 'DocEntry, DocNum, BPLId, U_venda_futura, CANCELED', 'DPI6': 'DocEntry, InstlmntID, InsTotal, PaidToDate',
                    'IV_IB_BillOfExchange': 'DocType, DocEntry, InstallmentID, Status', '@AR_CF_EVENTO': 'Code'})
        db.execute("INSERT INTO ORCT VALUES (5, 'N', '[PIX-BOLETO] x')")
        db.execute('INSERT INTO RCT2 VALUES (5, 203, 10, 1)')
        db.execute("INSERT INTO ODPI VALUES (10, 20, 4, 7, 'N')")
        db.execute('INSERT INTO DPI6 VALUES (10, 1, 100.0, ?)', (pago,))
        db.executemany('INSERT INTO "IV_IB_BillOfExchange" VALUES (203, 10, 1, ?)', [(s,) for s in situacoes])
        if avisado:
            db.execute("INSERT INTO \"@AR_CF_EVENTO\" VALUES ('PIX_BOLETO_REVISAR-10-1-C7')")
        return [(r['Revisar'], r['Aguardando'], r['Avisado']) for r in db.execute(BOLETOS, {'adiantamento': 0})]

    def test_do_pedido_a_confirmacao(self):
        self.assertEqual([(0, 0, 0)], self.fila(3))
        self.assertEqual([(0, 1, 0)], self.fila(12))
        self.assertEqual([], self.fila(5))

    def test_aguardando_continua_na_fila_depois_do_aviso_e_nao_vira_revisao(self):
        self.assertEqual([(0, 1, 1)], self.fila(12, avisado=True))
        self.assertEqual([(0, 1, 0)], self.fila(12, pago=60.0))

    def test_outro_boleto_ainda_cancelavel_e_tratado(self):
        self.assertEqual([(0, 0, 0)], self.fila(12, 3))

    def test_saldo_ou_situacao_desconhecida_vai_para_revisao_uma_vez(self):
        self.assertEqual([(1, 0, 0)], self.fila(3, pago=60.0))
        self.assertEqual([(1, 0, 0)], self.fila(7))
        self.assertEqual([], self.fila(7, avisado=True))


if __name__ == '__main__':
    unittest.main()
