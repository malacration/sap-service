"""Fixtures da consulta de lancamentos abertos da devolucao de venda futura. SQLite em memoria.

Nao substitui homologacao no HANA. Executar com python3 -m unittest discover
-s src/test/python -p 'test_devolucao_vf_lancamentos_sql.py'. Sem dependencias externas.
"""
import pathlib
import sqlite3
import unittest

SQL = pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/devolucao-vf-lancamentos-abertos.sql'
CLI, CTRL = 'CLI0002707', '2.1.2.001.00004'


class DevolucaoVfLancamentosSqlTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.db.row_factory = sqlite3.Row
        self.db.create_function('TO_NVARCHAR', 1, str)
        self.db.executescript('''
            CREATE TABLE OJDT (TransId INTEGER, Ref1 TEXT, TransCode TEXT, Memo TEXT);
            CREATE TABLE OINV (DocEntry INTEGER, DocNum INTEGER, U_venda_futura INTEGER, BPLId INTEGER,
                CardCode TEXT, TransId INTEGER, CANCELED TEXT DEFAULT 'N');
            CREATE TABLE ORIN (DocEntry INTEGER, DocNum INTEGER, CANCELED TEXT, U_conciliar_automatico TEXT);
            CREATE TABLE RIN1 (DocEntry INTEGER, BaseEntry INTEGER, BaseType INTEGER);
            CREATE TABLE JDT1 (TransId INTEGER, Line_ID INTEGER, Account TEXT, ShortName TEXT, BPLId INTEGER,
                BalDueDeb NUMERIC DEFAULT 0, BalDueCred NUMERIC DEFAULT 0);
            INSERT INTO OINV (DocEntry, DocNum, U_venda_futura, BPLId, CardCode, TransId)
                VALUES (270040, 75259, 658, 2, 'CLI0002707', 1525626);
            INSERT INTO ORIN VALUES (351225, 3209, 'N', '0');
            INSERT INTO RIN1 VALUES (351225, 270040, 13);
            INSERT INTO OJDT VALUES
                (1525641, '75259', 'VFET', 'Reclassificacao entrega. Mercadoria venda futura [658]. NF Num 75259'),
                (1549985, '3209', 'VFDV', 'Reclassificacao Devolucao venda futura [658]. NF Num 3209');
            INSERT INTO JDT1 VALUES
                (1525626, 0, '1.1.2.001.00001', 'CLI0002707', 2, 9617.60, 0),
                (1525626, 1, '4.1.1.001.00001', '4.1.1.001.00001', 2, 0, 0),
                (1525641, 0, '1.1.2.001.00001', 'CLI0002707', 2, 0, 22240.70),
                (1525641, 1, '2.1.2.001.00004', 'CLI0002707', 2, 22240.70, 0),
                (1549985, 0, '1.1.2.001.00001', 'CLI0002707', 2, 12623.10, 0),
                (1549985, 1, '2.1.2.001.00004', 'CLI0002707', 2, 0, 12623.10);
        ''')

    def tearDown(self):
        self.db.close()

    def query(self):
        sql = SQL.read_text()
        return [dict(r) for r in self.db.execute(sql, {'nota': 270040})]

    def test_devolucao_parcial_traz_nf_vfet_e_vfdv(self):
        got = {(r['Origem'], r['Account'] == CTRL, r['BalDueDeb'], r['BalDueCred']) for r in self.query()}
        self.assertEqual({
            ('NF', False, 9617.60, 0),
            ('VFET', False, 0, 22240.70),
            ('VFET', True, 22240.70, 0),
            ('VFDV', False, 12623.10, 0),
            ('VFDV', True, 0, 12623.10),
        }, got)
        self.assertEqual(5, len(self.query()))

    def test_vfet_de_outro_contrato_com_mesmo_docnum_nao_entra(self):
        self.db.execute("UPDATE OJDT SET Memo = 'Reclassificacao entrega. Mercadoria venda futura [999]. NF Num 75259' WHERE TransCode = 'VFET'")
        self.assertEqual(['NF', 'VFDV', 'VFDV'], sorted(r['Origem'] for r in self.query()))

    def test_vfet_de_outra_filial_nao_entra(self):
        self.db.execute('UPDATE JDT1 SET BPLId = 5 WHERE TransId = 1525641')
        self.assertNotIn('VFET', [r['Origem'] for r in self.query()])

    def test_saldo_zero_nao_entra(self):
        self.db.execute('UPDATE JDT1 SET BalDueDeb = 0, BalDueCred = 0')
        self.assertEqual([], self.query())

    def test_vfec_nao_entra(self):
        self.db.execute("UPDATE OJDT SET TransCode = 'VFEC' WHERE TransCode = 'VFET'")
        self.assertNotIn('VFET', [r['Origem'] for r in self.query()])

    def test_duas_devolucoes_com_mesmo_docnum_nao_duplicam_linhas(self):
        self.db.execute("INSERT INTO ORIN VALUES (351300, 3209, 'N', '0')")
        self.db.execute('INSERT INTO RIN1 VALUES (351300, 270040, 13)')
        rows = [(r['TransId'], r['LineId']) for r in self.query()]
        self.assertEqual(len(rows), len(set(rows)))

    def test_devolucao_pendente_do_estorno_aparece(self):
        self.assertNotIn('DEV_PENDENTE', [r['Origem'] for r in self.query()])
        self.db.execute("UPDATE ORIN SET U_conciliar_automatico = '1'")
        self.assertEqual(1, [r['Origem'] for r in self.query()].count('DEV_PENDENTE'))
        self.db.execute("UPDATE ORIN SET CANCELED = 'Y'")
        self.assertNotIn('DEV_PENDENTE', [r['Origem'] for r in self.query()])

    def test_nf_ambigua_com_outra_nf_mesmo_docnum_contrato_filial_inclusive_cancelada(self):
        self.assertNotIn('NF_AMBIGUA', [r['Origem'] for r in self.query()])
        self.db.execute("INSERT INTO OINV VALUES (270999, 75259, 658, 2, 'CLI0002707', 1, 'Y')")
        self.assertEqual(1, [r['Origem'] for r in self.query()].count('NF_AMBIGUA'))
        self.db.execute("UPDATE OINV SET BPLId = 3 WHERE DocEntry = 270999")
        self.assertNotIn('NF_AMBIGUA', [r['Origem'] for r in self.query()])


if __name__ == '__main__':
    unittest.main()
