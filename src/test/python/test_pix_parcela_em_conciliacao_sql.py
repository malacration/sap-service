"""Parcela em conciliacao manual (M), com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import sqlite3
import unittest
from pathlib import Path

SQL = (Path(__file__).resolve().parents[2] / 'main/resources/odbc/pix-parcela-em-conciliacao.sql').read_text()


class ParcelaEmConciliacaoTest(unittest.TestCase):
    def test_so_a_parcela_em_m(self):
        db = sqlite3.connect(':memory:')
        db.execute('CREATE TABLE DPI6 (DocEntry, InstlmntID, U_pix_consulta_final)')
        db.executemany('INSERT INTO DPI6 VALUES (?, ?, ?)', [(9, 1, 'M'), (9, 2, 'C'), (9, 3, None), (8, 2, 'M')])
        achadas = {p: db.execute(SQL, {'adiantamento': 9, 'parcela': p}).fetchall() for p in (1, 2, 3, 4)}
        self.assertEqual({1: [(1,)], 2: [], 3: [], 4: []}, achadas)


if __name__ == '__main__':
    unittest.main()
