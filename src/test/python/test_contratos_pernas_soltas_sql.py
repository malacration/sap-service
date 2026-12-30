"""Devolucao sem o estorno (VFDV) da entrega, nas pernas soltas da lista de contratos, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import pathlib
import re
import sqlite3
import unittest

ARQUIVO = pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/contratos-pernas-soltas.sql'
REDUTORA, CLIENTES = '2.1.2.001.00004', '1.1.2.001.00001'
TABELAS = {
    'OINV': 'DocEntry, DocNum, TransId, CardCode, BPLId, CANCELED, U_venda_futura, U_entrega_vf, U_TX_DocEntryRef',
    'INV9': 'DocEntry', 'ORIN': 'DocEntry, DocNum, TransId, CANCELED, U_venda_futura', 'RIN1': 'DocEntry, BaseType, BaseEntry',
    'OJDT': 'TransId, TransCode, Ref1, Memo, StornoToTr', 'JDT1': 'TransId, Account, ShortName, BPLId, BalDueDeb, BalDueCred',
    'ITR1': 'ReconNum, TransId', 'OITR': 'ReconNum, Canceled',
    'ODPI': 'DocEntry, DocNum, U_venda_futura, CANCELED, DocStatus, DocTotal, DpmAppl',
}


class DevolvidaSemEstornoSqlTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.db.create_function('TO_NVARCHAR', 1, lambda v: None if v is None else str(v))
        for tabela, colunas in TABELAS.items():
            self.db.execute(f'CREATE TABLE {tabela} ({colunas})')
        self.trans = 9000

    def lancar(self, codigo, ref, memo, conta, cliente='C1', filial=2, estorno_de=None, aberto=0):
        self.trans += 1
        self.db.execute('INSERT INTO OJDT VALUES (?,?,?,?,?)', (self.trans, codigo, str(ref), memo, estorno_de))
        self.db.execute('INSERT INTO JDT1 VALUES (?,?,?,?,0,?)', (self.trans, conta, cliente, filial, aberto))
        return self.trans

    def nota(self, id, contrato=1, reclassificada=True, aberto=50):
        """Nota de entrega id (numero 100 + id) reclassificada na redutora, com o saldo em aberto."""
        self.db.execute("INSERT INTO OINV VALUES (?,?,?,'C1',2,'N',?,'1',NULL)", (id, 100 + id, id, contrato))
        if reclassificada:
            self.lancar('VFET', 100 + id, f'Entrega NF Num {100 + id}', REDUTORA, aberto=aberto)

    def devolver(self, id, nota, cancelada='N'):
        """Devolucao id (numero 500 + id) da nota."""
        self.db.execute('INSERT INTO ORIN VALUES (?,?,?,?,1)', (id, 500 + id, 700 + id, cancelada))
        self.db.execute('INSERT INTO RIN1 VALUES (?,13,?)', (id, nota))

    def estornar(self, devolucao, conta=REDUTORA, **onde):
        return self.lancar('VFDV', 500 + devolucao, f'Devolucao NF Num {500 + devolucao}', conta, **onde)

    def sem_estorno(self):
        sql = '\n'.join(linha.split('--')[0] for linha in ARQUIVO.read_text().splitlines())
        sql = re.sub(r':contratos\b', '1', sql)
        return sorted(documento for _, tipo, documento, _ in self.db.execute(sql) if tipo == 'DEVOLVIDA_SEM_ESTORNO')

    def test_oito_notas_com_o_estorno_em_outra_conta_do_cliente_nao_sao_acusadas(self):
        for id in range(1, 9):
            self.nota(id)
            self.devolver(id, id)
            self.estornar(id, CLIENTES)
        self.assertEqual([], self.sem_estorno())
        # a nona nao tem estorno em conta nenhuma
        self.nota(9)
        self.devolver(9, 9)
        self.assertEqual([109], self.sem_estorno())

    def test_estorno_na_redutora_tambem_vale_e_o_desfeito_nao(self):
        self.nota(1)
        self.devolver(1, 1)
        estorno = self.estornar(1)
        self.assertEqual([], self.sem_estorno())
        self.lancar('VFDV', 501, 'Desfaz NF Num 501', REDUTORA, estorno_de=estorno)
        self.assertEqual([101], self.sem_estorno())

    def test_estorno_de_outro_cliente_filial_ou_devolucao_nao_serve(self):
        self.nota(1)
        self.devolver(1, 1)
        self.estornar(1, cliente='C2')
        self.estornar(1, filial=3)
        self.estornar(2)
        self.assertEqual([101], self.sem_estorno())

    def test_cada_devolucao_da_nota_precisa_do_seu(self):
        self.nota(1)
        self.devolver(1, 1)
        self.devolver(2, 1)
        self.estornar(1, CLIENTES)
        self.assertEqual([101], self.sem_estorno())
        self.estornar(2)
        self.assertEqual([], self.sem_estorno())

    def test_sem_nada_em_aberto_o_estorno_nao_falta(self):
        # a baixa ja foi feita por reconciliacao interna: lancar o VFDV seria estornar duas vezes
        self.nota(1, aberto=0)
        self.devolver(1, 1)
        self.assertEqual([], self.sem_estorno())
        self.nota(2, aberto=0.01)
        self.devolver(2, 2)
        self.assertEqual([102], self.sem_estorno())

    def test_sem_devolucao_ativa_ou_sem_reclassificacao_nao_ha_o_que_estornar(self):
        self.nota(1)
        self.nota(2)
        self.devolver(2, 2, cancelada='C')
        self.nota(3, reclassificada=False)
        self.devolver(3, 3)
        self.assertEqual([], self.sem_estorno())


if __name__ == '__main__':
    unittest.main()
