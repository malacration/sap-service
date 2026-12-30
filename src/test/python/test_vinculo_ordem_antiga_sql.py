"""Pedido que so tem o numero da ordem digitado, de antes de ela existir, fica fora das tres leituras da ordem. Em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import pathlib
import sqlite3
import unittest

PASTA = pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc'


class VinculoOrdemAntigaSqlTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.db.execute('CREATE TABLE "@ORD_CARREGAMENTO" (DocEntry, CreateDate)')
        self.db.execute('CREATE TABLE ORDR (DocEntry, DocNum, CardCode, CardName, DocStatus, CANCELED, UpdateDate)')
        self.db.execute('CREATE TABLE RDR1 (DocEntry, LineNum, ItemCode, WhsCode, Quantity, LineStatus, TargetType, U_ORD_CARREGAMENTO)')
        for cab, lin in (('OINV', 'INV1'), ('ODLN', 'DLN1')):
            self.db.execute(f'CREATE TABLE {cab} (DocEntry, DocNum, CANCELED, U_faturadoOrdemCarregamento)')
            self.db.execute(f'CREATE TABLE {lin} (DocEntry, LineNum, BaseType, BaseEntry, BaseLine, Quantity)')
        self.db.execute("INSERT INTO \"@ORD_CARREGAMENTO\" VALUES (70, '2026-12-29')")

    def pedido(self, entry, atualizado):
        """Fechado, com uma nota e uma entrega sem ordem."""
        self.db.execute("INSERT INTO ORDR VALUES (?, ?, 'C', 'N', 'C', 'N', ?)", (entry, entry, atualizado))
        self.db.execute("INSERT INTO RDR1 VALUES (?, 0, 'I', 'W', 2, 'C', 13, 70)", (entry,))
        for cab, lin in (('OINV', 'INV1'), ('ODLN', 'DLN1')):
            self.db.execute(f"INSERT INTO {cab} VALUES (?, ?, 'N', NULL)", (entry * 10, entry * 10))
            self.db.execute(f'INSERT INTO {lin} VALUES (?, 0, 17, ?, 0, 2)', (entry * 10, entry))

    def quantos(self, arquivo):
        return len(self.db.execute((PASTA / arquivo).read_text(), {'U_ORD_CARREGAMENTO': 70}).fetchall())

    def confere(self, esperado):
        for arquivo in ('linhas-pedidos-ordem.sql', 'notas-pedidos-ordem.sql', 'entregas-pedidos-ordem.sql'):
            self.assertEqual(esperado, self.quantos(arquivo), arquivo)

    def test_pedido_parado_desde_antes_da_ordem_fica_fora(self):
        self.pedido(1, '2025-11-21')
        self.confere(0)

    def test_pedido_vinculado_no_dia_da_ordem_ou_depois_continua(self):
        self.pedido(1, '2026-12-29')
        self.pedido(2, '2026-12-30')
        self.confere(2)

    def test_sem_data_de_alteracao_continua(self):
        self.pedido(1, None)
        self.confere(1)


if __name__ == '__main__':
    unittest.main()
