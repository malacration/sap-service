"""O valor em aberto, pago e comprometido do pedido para o PIX, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import math
import pathlib
import sqlite3
import unittest

SQL = (pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/pix-saldo-pedido.sql').read_text()
TABELAS = {
    'ORDR': 'DocEntry, DocTotal, TotalExpns, CardCode, BPLId, DocStatus, CANCELED, U_venda_futura, U_entrega_vf',
    'RDR1': 'DocEntry, GTotal, Quantity, OpenQty, LineStatus',
    'RDR3': 'DocEntry, LineTotal, PaidToDate, Status',
    'ODPI': 'DocEntry, U_TX_DocEntryRef, U_TX_DocTypeRef, DocTotal, PaidToDate, DpmAppl, DocStatus, CANCELED',
    'ORIN': 'DocEntry, CANCELED',
    'RIN1': 'DocEntry, BaseType, BaseEntry',
}


def ler(linhas, total=1000.0, despesas=0.0, fretes=(), adiantamentos=(), devolucoes=(), status='O', cancelado='N', contrato=None, entrega=None):
    """linhas: (GTotal, Quantity, OpenQty, LineStatus); adiantamentos: (DocEntry, DocTotal, PaidToDate, DpmAppl, DocStatus, CANCELED)."""
    db = sqlite3.connect(':memory:')
    db.row_factory = sqlite3.Row
    db.create_function('LEAST', 2, lambda *v: None if None in v else min(v))
    db.create_function('GREATEST', 2, lambda *v: None if None in v else max(v))
    db.create_function('FLOOR', 1, lambda v: None if v is None else float(math.floor(round(v, 6))))
    for tabela, colunas in TABELAS.items():
        db.execute(f'CREATE TABLE {tabela} ({colunas})')
    db.execute('INSERT INTO ORDR VALUES (1,?,?,?,2,?,?,?,?)', (total, despesas, 'C1', status, cancelado, contrato, entrega))
    db.executemany('INSERT INTO RDR1 VALUES (1,?,?,?,?)', linhas)
    db.executemany('INSERT INTO RDR3 VALUES (1,?,?,?)', fretes)
    db.executemany('INSERT INTO ODPI VALUES (?,1,17,?,?,?,?,?)', adiantamentos)
    # vizinhos que nao podem entrar na conta: outro pedido e o mesmo numero em outro tipo de documento
    db.execute("INSERT INTO RDR1 VALUES (2, 9999.0, 1.0, 1.0, 'O')")
    db.execute("INSERT INTO RDR3 VALUES (2, 9999.0, 0.0, 'O')")
    db.execute("INSERT INTO ODPI VALUES (901, 2, 17, 9999.0, 9999.0, 0.0, 'C', 'N')")
    db.execute("INSERT INTO ODPI VALUES (902, 1, 13, 9999.0, 9999.0, 0.0, 'C', 'N')")
    for nota, (adiantamento, cancelada) in enumerate(devolucoes, 1):
        db.execute('INSERT INTO ORIN VALUES (?,?)', (nota, cancelada))
        db.execute('INSERT INTO RIN1 VALUES (?,203,?)', (nota, adiantamento))
    linha, = db.execute(SQL, {'pedido': 1}).fetchall()
    return dict(linha)


INTEIRO = [(600.0, 6.0, 6.0, 'O'), (400.0, 4.0, 4.0, 'O')]
METADE = [(600.0, 6.0, 6.0, 'O'), (400.0, 4.0, 4.0, 'C'), (200.0, 2.0, 0.0, 'O')]


class PixSaldoPedidoSqlTest(unittest.TestCase):
    def aberto(self, esperado, *args, **kwargs):
        self.assertAlmostEqual(esperado, ler(*args, **kwargs)['ValorEmAberto'], 2)

    def test_pedido_sem_nada_faturado_vale_o_total_do_sap(self):
        self.aberto(987.65, INTEIRO, total=987.65)
        self.aberto(1100, INTEIRO, total=1100, despesas=100, fretes=[(100.0, 0.0, 'O')])

    def test_faturado_em_parte_conta_so_as_linhas_abertas(self):
        self.aberto(600, [(600.0, 6.0, 6.0, 'O'), (400.0, 4.0, 4.0, 'C')])
        self.aberto(250, [(1000.0, 4.0, 1.0, 'O')])
        self.aberto(500, METADE)

    def test_desconto_de_cabecalho_e_repartido_e_o_centavo_e_para_baixo(self):
        self.aberto(540, [(600.0, 6.0, 6.0, 'O'), (400.0, 4.0, 4.0, 'C')], total=900)
        self.aberto(33.33, [(100.0, 3.0, 1.0, 'O')], total=100)

    def test_frete_ja_faturado_nao_volta_e_o_aberto_entra_inteiro(self):
        linhas = [(1000.0, 4.0, 1.0, 'O')]
        self.aberto(250, linhas, total=1100, despesas=100, fretes=[(100.0, 100.0, 'C')])
        self.aberto(350, linhas, total=1100, despesas=100, fretes=[(100.0, 0.0, 'O')])
        self.aberto(280, linhas, total=1100, despesas=100, fretes=[(60.0, 30.0, 'O'), (40.0, 40.0, 'C')])

    def test_mercadoria_inteira_com_frete_ja_faturado_nao_vale_o_total(self):
        self.aberto(1000, INTEIRO, total=1100, despesas=100, fretes=[(100.0, 100.0, 'C')])
        self.aberto(1040, INTEIRO, total=1100, despesas=100, fretes=[(100.0, 60.0, 'O')])

    def test_pedido_fechado_cancelado_ou_sem_linha_aberta_e_zero(self):
        self.aberto(0, INTEIRO, status='C')
        self.aberto(0, INTEIRO, cancelado='Y')
        self.aberto(0, [(1000.0, 1.0, 0.0, 'C')], total=1100, despesas=100, fretes=[(100.0, 0.0, 'O')])

    def valores(self, esperado, *adiantamentos, **kwargs):
        linha = ler(INTEIRO, adiantamentos=adiantamentos, **kwargs)
        self.assertEqual(esperado, (linha['ValorPago'], linha['ValorComprometido']))

    def test_adiantamento_conta_o_que_ainda_nao_foi_usado(self):
        self.valores((0, 0))
        self.valores((300, 300), (1, 300.0, 300.0, 0.0, 'C', 'N'))
        self.valores((100, 100), (1, 300.0, 300.0, 200.0, 'C', 'N'))
        self.valores((0, 0), (1, 300.0, 300.0, 300.0, 'C', 'N'))
        self.valores((0, 300), (1, 300.0, 0.0, 0.0, 'O', 'N'))
        self.valores((150, 450), (1, 300.0, 50.0, 0.0, 'O', 'N'), (2, 150.0, 100.0, 0.0, 'O', 'N'))

    def test_adiantamento_cancelado_ou_devolvido_nao_conta(self):
        self.valores((0, 0), (1, 300.0, 300.0, 0.0, 'C', 'Y'))
        self.valores((0, 0), (1, 300.0, 300.0, 0.0, 'C', 'N'), devolucoes=[(1, 'N')])
        self.valores((300, 300), (1, 300.0, 300.0, 0.0, 'C', 'N'), devolucoes=[(1, 'Y')])

    def test_entrega_de_contrato_vem_marcada(self):
        marcas = lambda **kwargs: (lambda r: (r['Contrato'], r['EntregaVF']))(ler(INTEIRO, **kwargs))
        self.assertEqual((0, 0), marcas())
        self.assertEqual((77, 1), marcas(contrato=77, entrega=1))


if __name__ == '__main__':
    unittest.main()
