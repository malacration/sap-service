"""O ICMS desonerado do frete por linha (odbc/frete-desonerado-pedidos.sql), em SQLite e sem traducao.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import pathlib
import sqlite3
import unittest

SQL = (pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/frete-desonerado-pedidos.sql').read_text()


class FreteDesoneradoSqlTest(unittest.TestCase):
    def test_so_o_imposto_do_frete_sem_negociado(self):
        db = sqlite3.connect(':memory:')
        db.execute('CREATE TABLE RDR3 (DocEntry, LineNum, U_frete_negociado)')
        db.execute('CREATE TABLE RDR4 (DocEntry, LineNum, GroupNum, RelateType, Unencumbrd, TaxSum)')
        db.executemany('INSERT INTO RDR3 VALUES (?,?,?)', [(1, 1, None), (1, 2, 90), (2, 0, 0), (3, 0, None)])
        db.executemany('INSERT INTO RDR4 VALUES (?,?,?,?,?,?)', [
            (1, 0, 1, 13, 'Y', 42.26), (1, 1, 1, 13, 'Y', 26.14),
            (1, 0, 2, 13, 'Y', 10), (1, 0, 1, 13, 'N', 7), (1, 0, 1, 1, 'Y', 99),
            (2, 0, 0, 13, 'Y', 57), (3, 0, 0, 13, 'Y', 5)])
        linhas = db.execute(SQL.replace(':pedidos', '1,2')).fetchall()
        self.assertEqual([(1, 0, 42.26), (1, 1, 26.14), (2, 0, 57)], sorted(linhas))


if __name__ == '__main__':
    unittest.main()
