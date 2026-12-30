"""A tabela de casos da entrega liquida (a mesma do EntregasComSaqueDiretoTest) contra os SQLs, em SQLite e sem traducao.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import json
import pathlib
import sqlite3
import unittest

RAIZ = pathlib.Path(__file__).resolve().parents[2]
CASOS = json.loads((RAIZ / 'test/resources/fixtures/entregas-vf-casos.json').read_text())
CAB = 'DocEntry, DocNum, TransId, U_venda_futura, CANCELED, DocStatus, DocDate, DpmAmntSC, U_entrega_vf, U_vf_estornada'
LIN = 'DocEntry, ItemCode, Quantity, OpenQty, LineStatus, BaseType, BaseEntry'


def banco(caso, contratado):
    db = sqlite3.connect(':memory:')
    db.row_factory = sqlite3.Row
    db.create_function('LEAST', 2, min)
    for tabela, colunas in {'OINV': CAB, 'ORIN': CAB, 'OQUT': CAB, 'ORDR': CAB, 'INV1': LIN, 'RIN1': LIN, 'QUT1': LIN, 'RDR1': LIN,
                            'ITR1': 'ReconNum, TransId', 'OITR': 'ReconNum, Canceled', '@AR_CF_LINHA': 'DocEntry, U_itemCode, U_quantity',
                            '@AR_CONTRATO_FUTURO': 'DocEntry, DocNum, U_cardCode, U_cardName, U_filial, U_status'}.items():
        db.execute(f'CREATE TABLE "{tabela}" ({colunas})')
    db.execute("INSERT INTO \"@AR_CONTRATO_FUTURO\" VALUES (1, 1, 'C1', 'Cliente', 2, 'entregue')")
    db.execute('INSERT INTO "@AR_CF_LINHA" VALUES (1, \'A\', ?)', (contratado,))
    for d in caso['docs']:
        cab, lin = ('OINV', 'INV1') if d['tipo'] == 'nota' else ('ORIN', 'RIN1')
        db.execute(f'INSERT INTO {cab} VALUES (?,?,?,1,?,?,?,?,?,?)',
                   (d['id'], d['id'], d['id'], 'Y' if d.get('cancelada') else 'N', 'C', '2026-12-01', d.get('saque', 0),
                    str(d.get('entrega', 1)) if cab == 'OINV' else '0', int(d.get('marcada', False))))
        db.execute(f'INSERT INTO {lin} VALUES (?,?,?,0,?,?,?)',
                   (d['id'], d.get('item', 'A'), d['qtd'], 'C', 13 if 'base' in d else -1, d.get('base')))
        if 'conciliada' in d:
            db.execute("INSERT INTO OITR VALUES (?, 'N')", (d['id'],))
            db.executemany('INSERT INTO ITR1 VALUES (?,?)', [(d['id'], d['id']), (d['id'], d['conciliada'])])
    return db


class EntregasVfSqlTest(unittest.TestCase):
    def test_tabela_de_casos(self):
        for caso in CASOS:
            contratado = caso['entregue'] + 1
            db = banco(caso, contratado)

            def ler(nome, banco_=db):
                sql = (RAIZ / f'main/resources/odbc/{nome}.sql').read_text()
                return [dict(r) for r in banco_.execute(sql, {'contrato': 1, 'apropriacao': 'ADT'})]
            with self.subTest(caso['caso']):
                self.assertEqual([caso['entregue']], [r['Entregue'] for r in ler('saldo-itens-contrato')])
                self.assertEqual([('A', caso['entregue'])], [(r['Item'], r['Entregue']) for r in ler('correcao-pendencias-entregas')])
                self.assertEqual([1], [r['DocEntry'] for r in ler('contratos-com-saldo')])
                self.assertEqual([], ler('contratos-com-saldo', banco(caso, caso['entregue'])))
                # a revisao so olha contrato com devolucao ou nota cancelada
                revisao = [(r['Item'], r['Entregue']) for r in ler('contratos-status-revisao')]
                self.assertIn(revisao, [[('A', caso['entregue'])]] + ([[]] if all(d['tipo'] == 'nota' and not d.get('cancelada') for d in caso['docs']) else []))
                entregas = {d['id'] for d in caso['docs'] if d['tipo'] == 'nota' and d.get('entrega', 1) and not d.get('cancelada')}
                self.assertEqual(entregas, {r['Nota'] for r in ler('devolvido-por-nota')})
                self.assertEqual({d['conciliada'] for d in caso['docs'] if 'conciliada' in d}, {r['Nota'] for r in ler('notas-devolvidas-sem-base')})


if __name__ == '__main__':
    unittest.main()
