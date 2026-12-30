"""O frete ja cobrado por pedido (odbc/frete-cobrado-pedidos.sql), em SQLite e sem traducao.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import pathlib
import sqlite3
import unittest

SQL = (pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/frete-cobrado-pedidos.sql').read_text()


class FreteCobradoSqlTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        for tabela in ('ORDR', 'OINV', 'ORIN'):
            self.db.execute(f'CREATE TABLE {tabela} (DocEntry, TotalExpns, CANCELED)')
        for tabela in ('INV1', 'DLN1', 'RIN1'):
            self.db.execute(f'CREATE TABLE {tabela} (DocEntry, LineNum, BaseType, BaseEntry, BaseLine)')
        for pedido in (1, 2):
            self.db.execute("INSERT INTO ORDR VALUES (?, 30, 'N')", (pedido,))

    def doc(self, cab, lin, entry, frete, bases, cancelado='N'):
        self.db.execute(f'INSERT INTO {cab} VALUES (?,?,?)', (entry, frete, cancelado))
        self.linhas(lin, entry, bases)

    def linhas(self, lin, entry, bases):
        self.db.executemany(f'INSERT INTO {lin} VALUES (?,?,?,?,?)', [(entry, i, *b) for i, b in enumerate(bases)])

    def nota(self, entry, frete, bases, **k): self.doc('OINV', 'INV1', entry, frete, bases, **k)
    def devolucao(self, entry, frete, bases, **k): self.doc('ORIN', 'RIN1', entry, frete, bases, **k)

    def ler(self, *pedidos):
        sql = SQL.replace(':pedidos', ','.join(map(str, pedidos or (1,))))
        linhas = {r[0]: r[1:] for r in self.db.execute(sql)}
        return linhas if pedidos else linhas[1]

    def test_sem_nota_volta_zero_e_pedido_inexistente_nao_volta(self):
        self.assertEqual({1: (0, 0), 2: (0, 0)}, self.ler(1, 2, 99))

    def test_nota_de_varias_linhas_conta_uma_vez_e_soma_as_notas(self):
        self.nota(10, 30, [(17, 1, 0), (17, 1, 1)])
        self.assertEqual(30, self.ler()[0])
        self.nota(11, 30, [(17, 1, 2)])
        self.assertEqual(60, self.ler()[0])

    def test_nota_cancelada_nao_conta(self):
        self.nota(10, 30, [(17, 1, 0)], cancelado='Y')
        self.nota(11, 30, [(17, 1, 0)], cancelado='C')
        self.assertEqual(0, self.ler()[0])

    def test_nota_por_entrega_conta_uma_vez(self):
        self.linhas('DLN1', 50, [(17, 1, 0), (17, 1, 1)])
        self.nota(10, 30, [(15, 50, 0), (15, 50, 1)])
        self.assertEqual((30, 0), self.ler())

    def test_devolucao_abate_uma_vez_e_cancelada_nao(self):
        self.nota(10, 30, [(17, 1, 0), (17, 1, 1)])
        self.devolucao(20, 7.5, [(13, 10, 0), (13, 10, 1)])
        self.devolucao(21, 30, [(13, 10, 0)], cancelado='Y')
        self.assertEqual(22.5, self.ler()[0])
        self.devolucao(22, 22.5, [(13, 10, 1)])
        self.assertEqual(0, self.ler()[0])

    def test_devolucao_de_nota_cancelada_ou_sem_ligacao_nao_abate(self):
        self.nota(10, 30, [(17, 1, 0)], cancelado='Y')
        self.nota(11, 30, [(17, 1, 0)])
        self.devolucao(20, 30, [(13, 10, 0)])
        self.devolucao(21, 30, [(-1, None, None)])
        self.assertEqual(30, self.ler()[0])

    def test_frete_de_dois_pedidos_e_avisado_nos_dois_so_quando_ha_frete(self):
        self.nota(10, 0, [(17, 1, 0), (17, 2, 0)])
        self.assertEqual({1: (0, 0), 2: (0, 0)}, self.ler(1, 2))
        self.nota(11, 30, [(17, 1, 1), (17, 2, 1)])
        self.assertEqual([1, 1], [v[1] for v in self.ler(1, 2).values()])
        self.assertEqual(1, self.ler()[1])

    def test_devolucao_de_dois_pedidos_e_avisada(self):
        self.nota(10, 30, [(17, 1, 0)])
        self.nota(11, 30, [(17, 2, 0)])
        self.devolucao(20, 60, [(13, 10, 0), (13, 11, 0)])
        self.assertEqual([1, 1], [v[1] for v in self.ler(1, 2).values()])


if __name__ == '__main__':
    unittest.main()
