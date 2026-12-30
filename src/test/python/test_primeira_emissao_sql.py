"""De onde se conta o prazo do contrato, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import pathlib
import sqlite3
import unittest

SQL = (pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/contrato-primeira-emissao.sql').read_text()
# a marca que PlanosEqualizacaoService grava: '<operacao do plano>|<parcela>'
EQUALIZACAO = 'equalizar:1:0123456789abcdef|1'


class PrimeiraEmissaoTest(unittest.TestCase):
    def inicio(self, *titulos):
        """titulos: (DocDate, U_operacao_portal)."""
        db = sqlite3.connect(':memory:')
        db.execute('CREATE TABLE ODPI (CardCode, Comments, DocDate, U_operacao_portal)')
        db.executemany("INSERT INTO ODPI VALUES ('C1', 'Contrato 1', ?, ?)", titulos)
        db.execute("INSERT INTO ODPI VALUES ('C1', 'Contrato 11', '2020-01-01', NULL)")
        return db.execute(SQL, {'cliente': 'C1', 'texto': 'Contrato 1'}).fetchone()[0]

    def test_sem_titulo_conta_da_criacao(self):
        self.assertIsNone(self.inicio())

    def test_emissao_comum_vale_mesmo_com_equalizacoes_depois_ou_no_mesmo_dia(self):
        self.assertEqual('2026-02-01', self.inicio(('2026-02-01', None)))
        self.assertEqual('2026-02-01', self.inicio(('2026-02-01', 'emissao-adiantamentos:1:abc|1'), ('2026-03-01', EQUALIZACAO)))
        self.assertEqual('2026-02-01', self.inicio(('2026-02-01', None), ('2026-02-01', EQUALIZACAO)))

    def test_equalizacao_como_primeira_emissao_continua_contando_da_criacao(self):
        self.assertIsNone(self.inicio(('2026-02-01', EQUALIZACAO)))
        self.assertIsNone(self.inicio(('2026-02-01', EQUALIZACAO), ('2026-03-01', EQUALIZACAO)))
        self.assertIsNone(self.inicio(('2026-02-01', EQUALIZACAO), ('2026-03-01', None)))


if __name__ == '__main__':
    unittest.main()
