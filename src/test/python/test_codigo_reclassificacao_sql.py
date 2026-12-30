"""Codigo que vale para a reclassificacao (VFET/VFEC) em mes bloqueado. SQLite em memoria.

python3 -B -m unittest discover -s src/test/python -p 'test_codigo_reclassificacao_sql.py'
"""
import pathlib
import re
import sqlite3
import unittest

SQL = pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc'


def limpo(caminho):
    return '\n'.join(l.split('--')[0] for l in caminho.read_text().splitlines())


def carregar(nome):
    """Como o SqlResource: tira comentario e traz o trecho."""
    return re.sub(r'\{\{([a-z-]+):(\w+)}}', lambda m: limpo(SQL / f'trecho/{m[1]}.sql').replace('{j}', m[2]), limpo(SQL / f'{nome}.sql'))


class CodigoReclassificacaoSqlTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.db.create_function('TO_NVARCHAR', 1, str)
        self.db.executescript("""
            CREATE TABLE OFPR (AbsEntry INTEGER, PeriodStat TEXT);
            CREATE TABLE OJDT (TransId INTEGER, Ref1 TEXT, TransCode TEXT, FinncPriod INTEGER, StornoToTr INTEGER);
            CREATE TABLE JDT1 (TransId INTEGER, BalDueDeb NUMERIC);
            CREATE TABLE ITR1 (ReconNum INTEGER, TransId INTEGER);
            CREATE TABLE OITR (ReconNum INTEGER, Canceled TEXT);
            CREATE TABLE OINV (DocEntry INTEGER, DocNum INTEGER, TransId INTEGER, CANCELED TEXT, U_TX_DocEntryRef INTEGER);
            INSERT INTO OFPR VALUES (1, 'Y'), (2, 'C'), (3, 'N');
            INSERT INTO OINV VALUES (500, 9001, 50, 'N', NULL), (501, 9002, 51, 'N', NULL);
        """)

    def lancar(self, codigo, periodo, apropriacao=None, recon='N', nota=500, aberto=0):
        """apropriacao = CANCELED da apropriacao conciliada com o lancamento 1 (nota 9001); nota = a nota dela."""
        self.db.execute("INSERT INTO OJDT VALUES (1, '9001', ?, ?, NULL)", (codigo, periodo))
        self.db.execute("INSERT INTO JDT1 VALUES (1, ?)", (aberto,))
        if apropriacao:
            self.db.execute("INSERT INTO OINV VALUES (77, 77, 7, ?, ?)", (apropriacao, nota))
            self.db.execute("INSERT INTO OITR VALUES (9, ?)", (recon,))
            self.db.execute("INSERT INTO ITR1 VALUES (9, 1), (9, 7)")
        return self.db.execute(carregar('reclassificacoes-codigo-divergente')).fetchall()

    def test_vfet_conciliado_com_a_apropriacao_vale_vfec(self):
        self.assertEqual([(1, 'VFEC', 'N')], self.lancar('VFET', 1, 'N'))

    def test_status_c_segue_o_rotulo(self):
        self.assertEqual([], self.lancar('VFEC', 2, 'N'))

    def test_vfec_sem_apropriacao_em_mes_aberto_ou_c_continua_vfec(self):
        self.assertEqual([], self.lancar('VFEC', 2))
        self.db.execute('UPDATE OJDT SET FinncPriod = 3')
        self.assertEqual([], self.db.execute(carregar('reclassificacoes-codigo-divergente')).fetchall())

    def test_vfec_de_mes_bloqueado_com_apropriacao_desfeita_vale_vfet(self):
        self.assertEqual([(1, 'VFET', 'S')], self.lancar('VFEC', 1, 'Y', recon='Y', aberto=100))

    def test_apropriacao_de_outra_nota_nao_conta(self):
        self.assertEqual([], self.lancar('VFET', 1, 'N', nota=501))

    def test_conciliacao_ou_apropriacao_cancelada_nao_conta(self):
        self.assertEqual([], self.lancar('VFET', 1, 'N', recon='Y'))
        self.db.execute("UPDATE OITR SET Canceled = 'N'")
        self.db.execute("UPDATE OINV SET CANCELED = 'Y' WHERE DocEntry = 77")
        self.assertEqual([], self.db.execute(carregar('reclassificacoes-codigo-divergente')).fetchall())

    def test_so_o_status_y_bloqueia(self):
        self.db.execute("INSERT INTO OJDT VALUES (1, '1', 'VFET', 1, NULL), (2, '2', 'VFET', 2, NULL), (3, '3', 'VFET', 3, NULL)")
        sql = carregar('lancamentos-mes-bloqueado').replace(':lancamentos', '1, 2, 3')
        self.assertEqual([(1,)], self.db.execute(sql).fetchall())


if __name__ == '__main__':
    unittest.main()
