"""A conta do adiantamento e a do cadastro do cliente na busca de candidatos a vinculo, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import pathlib
import sqlite3
import unittest

SQL = (pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc/vinculo-adiantamentos-candidatos.sql').read_text()
CLIENTES, OUTRA = '1.1.2.001.00001', '1.1.2.004.00001'
TABELAS = {
    '@AR_CONTRATO_FUTURO': 'DocEntry, U_cardCode, U_filial, U_orderDocEntry',
    'OCRD': 'CardCode, DebPayAcct',
    'ODPI': 'DocEntry, DocNum, DocDate, CardCode, BPLId, DocTotal, PaidToDate, CANCELED, DocStatus, CtlAccount, U_venda_futura, '
            'TransId, U_TX_DocTypeRef, U_TX_DocEntryRef, DpmAppl',
    'OJDT': 'TransId',
    'ORDR': 'DocEntry, DocStatus, CANCELED',
    'ORCT': 'DocEntry, Canceled',
    'RCT2': 'DocEntry, DocNum, InvType, SumApplied',
    'DPI6': 'DocEntry, InsTotal, PaidToDate',
    'OITR': 'ReconNum, Canceled',
    'ITR1': 'ReconNum, SrcObjTyp, SrcObjAbs',
    'ORIN': 'DocEntry, CANCELED',
    'RIN1': 'DocEntry, BaseType, BaseEntry',
}


def ler(conta_cadastro, adiantamentos):
    db = sqlite3.connect(':memory:')
    db.row_factory = sqlite3.Row
    for tabela, colunas in TABELAS.items():
        db.execute(f'CREATE TABLE "{tabela}" ({colunas})')
    db.execute('INSERT INTO "@AR_CONTRATO_FUTURO" VALUES (1, ?, 2, 10)', ('C1',))
    if conta_cadastro is not None:
        db.execute('INSERT INTO OCRD VALUES (?, ?)', ('C1', conta_cadastro))
    db.execute('INSERT INTO OCRD VALUES (?, ?)', ('C2', OUTRA))
    for doc, cliente, filial, conta in adiantamentos:
        db.execute("INSERT INTO ODPI VALUES (?,?,'2026-12-01',?,?,100.0,100.0,'N','C',?,NULL,?,NULL,NULL,0)",
                   (doc, doc, cliente, filial, conta, doc))
        db.execute('INSERT INTO DPI6 VALUES (?, 100.0, 100.0)', (doc,))
    return {r['DocEntry']: (r['CtlAccount'], r['ContaCliente']) for r in db.execute(SQL, {'contrato': 1})}


class VinculoCandidatosSqlTest(unittest.TestCase):
    def test_cada_adiantamento_vem_uma_vez_com_a_conta_dele_e_a_do_cadastro(self):
        lidos = ler(CLIENTES, [(5, 'C1', 2, CLIENTES), (6, 'C1', 2, OUTRA), (7, 'C1', 4, CLIENTES), (8, 'C2', 2, OUTRA)])
        self.assertEqual({5: (CLIENTES, CLIENTES), 6: (OUTRA, CLIENTES)}, lidos)

    def test_cliente_sem_cadastro_nao_some_com_o_adiantamento(self):
        self.assertEqual({5: (CLIENTES, None)}, ler(None, [(5, 'C1', 2, CLIENTES)]))


if __name__ == '__main__':
    unittest.main()
