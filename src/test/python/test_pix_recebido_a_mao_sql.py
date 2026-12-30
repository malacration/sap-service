"""Adiantamento cujo PIX o financeiro recebeu a mao na nota, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import sqlite3
import unittest
from pathlib import Path

SQL = (Path(__file__).resolve().parents[2] / 'main/resources/odbc/adiantamento-pix-recebido-a-mao.sql').read_text()
TABELAS = {
    'ODPI': 'DocEntry, DocTotal, DocStatus, CANCELED, U_venda_futura, U_TX_DocTypeRef, U_TX_DocEntryRef, PaidToDate, DpmAppl',
    'DPI6': 'DocEntry, U_pix_reference',
    'INV1': 'DocEntry, LineNum, BaseType, BaseEntry',
    'OINV': 'DocEntry, DocTotal, PaidToDate, CANCELED',
    'RCT2': 'DocNum, DocEntry, InvType, SumApplied',
    'ORCT': 'DocEntry, DocNum, Canceled, DocTotal, U_pix_reference',
    'RIN1': 'DocEntry, BaseType, BaseEntry',
    'ORIN': 'DocEntry, CANCELED',
}


class RecebidoAMaoTest(unittest.TestCase):
    def setUp(self):
        """O caso do ODPI 8946: pedido 1, nota 21 com duas linhas, recebimento 31 feito a mao, tudo no mesmo valor."""
        self.db = sqlite3.connect(':memory:')
        for tabela, colunas in TABELAS.items():
            self.db.execute(f'CREATE TABLE "{tabela}" ({colunas})')
        self.db.execute("INSERT INTO ODPI VALUES (9, 100, 'O', 'N', NULL, 17, 1, 0, 0)")
        self.db.execute("INSERT INTO DPI6 VALUES (9, 'ref')")
        self.db.execute("INSERT INTO OINV VALUES (21, 100, 100, 'N')")
        self.db.executemany('INSERT INTO INV1 VALUES (21, ?, 17, 1)', [(0,), (1,)])
        self.db.execute('INSERT INTO RCT2 VALUES (31, 21, 13, 100)')
        self.db.execute("INSERT INTO ORCT VALUES (31, 531, 'N', 100, NULL)")

    def achado(self):
        return self.db.execute(SQL, {'adiantamento': 9}).fetchall()

    def test_caso_conhecido(self):
        self.assertEqual([(31, 531)], self.achado())

    def test_qualquer_diferenca_segue_o_caminho_normal(self):
        casos = {
            'recebimento cancelado': "UPDATE ORCT SET Canceled = 'Y'",
            'recebimento do portal': "UPDATE ORCT SET U_pix_reference = 'ref'",
            'recebimento de outro valor': 'UPDATE ORCT SET DocTotal = 150',
            'recebimento aplicado em parte': 'UPDATE RCT2 SET SumApplied = 90',
            'nota de outro valor': 'UPDATE OINV SET DocTotal = 120, PaidToDate = 120',
            'nota ainda em aberto': 'UPDATE OINV SET PaidToDate = 90',
            'nota cancelada': "UPDATE OINV SET CANCELED = 'Y'",
            'segunda nota do pedido em aberto': [
                "INSERT INTO OINV VALUES (22, 40, 0, 'N')", 'INSERT INTO INV1 VALUES (22, 0, 17, 1)'],
            'sem referencia (9250, 9289, 10074)': 'UPDATE DPI6 SET U_pix_reference = NULL',
            'referencia vazia': "UPDATE DPI6 SET U_pix_reference = ''",
            'sem pedido (9919)': 'UPDATE ODPI SET U_TX_DocTypeRef = NULL, U_TX_DocEntryRef = NULL',
            'de contrato': 'UPDATE ODPI SET U_venda_futura = 5',
            'adiantamento pago': 'UPDATE ODPI SET PaidToDate = 100',
            'adiantamento abatido': 'UPDATE ODPI SET DpmAppl = 10',
            'adiantamento encerrado': "UPDATE ODPI SET DocStatus = 'C'",
            'adiantamento devolvido': ['INSERT INTO RIN1 VALUES (41, 203, 9)', "INSERT INTO ORIN VALUES (41, 'N')"],
            'outro adiantamento aberto no pedido': "INSERT INTO ODPI VALUES (10, 100, 'O', 'N', NULL, 17, 1, 0, 0)",
        }
        for nome, comandos in casos.items():
            with self.subTest(nome):
                self.setUp()
                for comando in [comandos] if isinstance(comandos, str) else comandos:
                    self.db.execute(comando)
                self.assertEqual([], self.achado())

    def test_o_que_foi_cancelado_nao_atrapalha(self):
        self.db.execute("INSERT INTO OINV VALUES (22, 40, 0, 'Y')")
        self.db.execute('INSERT INTO INV1 VALUES (22, 0, 17, 1)')
        self.db.execute("INSERT INTO ODPI VALUES (10, 100, 'O', 'Y', NULL, 17, 1, 0, 0)")
        self.db.execute('INSERT INTO RIN1 VALUES (41, 203, 9)')
        self.db.execute("INSERT INTO ORIN VALUES (41, 'Y')")
        self.assertEqual([(31, 531)], self.achado())


if __name__ == '__main__':
    unittest.main()
