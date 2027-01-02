"""A lista de contratos de venda futura: quem ve o que (velha x nova), valores, filtros e paginas, com o SQL de verdade em SQLite.

Nao substitui o HANA. Rodar: python3 -m unittest discover -s src/test/python -p 'test_*_sql.py'
"""
import itertools
import pathlib
import re
import sqlite3
import unittest

RECURSOS = pathlib.Path(__file__).resolve().parents[2] / 'main/resources/odbc'
# A regra de acesso da lista antiga (contratos-vendafutura-v2.sql), copiada quando a view saiu: e o que a lista nova tem de repetir.
ACESSO_ANTIGO = '''SELECT c."DocEntry" FROM "@AR_CONTRATO_FUTURO" c
INNER JOIN "@AR_CF_LINHA" l ON l."DocEntry" = c."DocEntry"
INNER JOIN "OSLP" v ON c."U_vendedor" = v."SlpCode"
INNER JOIN "OBPL" b ON c."U_filial" = b."BPLId"
INNER JOIN "ORDR" p ON p."DocEntry" = c."U_orderDocEntry"
WHERE (c."U_vendedor" = :vendedor OR c."U_vendedor" < :superVendedor OR c."U_filial" IN (:filiais))
  AND (c."DocEntry" = :idContrato OR c."DocEntry" < :idContratoIsFilter)
  AND (c."U_filial" = :filial OR c."U_filial" < :filialIsFilter)
  AND (c."U_cardCode" = :cliente OR c."U_cardCode" < :clienteIsFilter)
  AND (c."U_status" = :status OR c."U_status" < :statusIsFilter)
GROUP BY c."DocEntry", c."U_dataCriacao" ORDER BY c."U_dataCriacao" DESC, c."DocEntry" DESC'''
TABELAS = {
    '@AR_CONTRATO_FUTURO': 'DocEntry, DocNum, Series, U_orderDocEntry, U_cardCode, U_cardName, U_vendedor, U_filial, U_valorFrete, '
                           'U_valorProdutos, U_Localidade, U_RegiaoCode, U_condicaoPagamento, U_status, U_dataCriacao',
    '@AR_CF_LINHA': 'DocEntry, U_itemCode, U_quantity, U_precoNegociado',
    'OSLP': 'SlpCode, SlpName', 'OBPL': 'BPLId, BPLName', 'ORDR': 'DocEntry, DocNum', 'OCTG': 'GroupNum, PymntGroup',
    'OINV': 'DocEntry, TransId, CANCELED, U_entrega_vf, U_venda_futura, U_vf_estornada, DocTotal, DpmAmnt',
    'INV1': 'DocEntry, ItemCode, Quantity, BaseType',
    'ORIN': 'DocEntry, TransId, CANCELED, U_venda_futura, DocTotal, DpmAmnt, DpmAmntSC',
    'RIN1': 'DocEntry, ItemCode, Quantity, BaseType, BaseEntry',
    'ITR1': 'ReconNum, TransId', 'OITR': 'ReconNum, Canceled',
    'ODPI': 'DocEntry, U_venda_futura, CANCELED, DocStatus, DocTotal, PaidToDate, DocDueDate, U_TX_DocEntryRef, U_TX_DocTypeRef',
    'INV3': 'DocEntry, ExpnsCode, LineTotal, U_frete_negociado', 'RIN3': 'DocEntry, ExpnsCode, LineTotal, U_frete_negociado',
    'RCT2': 'DocEntry, DocNum, InvType, SumApplied', 'ORCT': 'DocEntry, Canceled',
}
TODOS = dict(todos=1, vendedor=-2, filiais=[-2], idContrato=-1, filial=-1, cliente='-1', vendedorFiltro=-2, status=['todos'])
PAGINA = dict(hoje='2026-12-30', apropriacao='APROP', soProblemas=0, problemas=[-2], soDesbalanceados=0, soPendentes=0, soVencidos=0,
              aposContrato=0, aposData='1900-01-01')


def carregar(nome):
    def limpo(caminho):
        return '\n'.join(linha.split('--')[0] for linha in (RECURSOS / caminho).read_text().splitlines())
    return re.sub(r'\{\{([a-z-]+):(\w+)}}', lambda m: limpo(f'trecho/{m[1]}.sql').replace('{j}', m[2]), limpo(nome))


LISTA, IDS, VENDEDORES = (carregar(f'contratos-lista{s}.sql') for s in ('', '-ids', '-vendedores'))


class Banco:
    def __init__(self):
        self.db = sqlite3.connect(':memory:')
        self.db.row_factory = sqlite3.Row
        self.db.create_function('LEAST', 2, lambda *v: None if None in v else min(v))
        for tabela, colunas in TABELAS.items():
            self.db.execute(f'CREATE TABLE "{tabela}" ({colunas})')
        self.por('OCTG', GroupNum=76, PymntGroup='VF 3X')

    def por(self, tabela, **valores):
        self.db.execute(f'INSERT INTO "{tabela}" ({",".join(valores)}) VALUES ({",".join("?" * len(valores))})', list(valores.values()))

    def contrato(self, id, vendedor=1, filial=2, cliente='C1', status='aberto', data='2026-12-01', frete=0.0, itens=(('A', 10.0, 5.0),),
                 falta=()):
        """falta: o que nao existe no SAP para este contrato (OSLP, OBPL, ORDR)."""
        self.por('@AR_CONTRATO_FUTURO', DocEntry=id, DocNum=id, Series=1, U_orderDocEntry=id + 5000, U_cardCode=cliente, U_cardName='Cliente',
                 U_vendedor=vendedor, U_filial=filial, U_valorFrete=frete, U_valorProdutos=sum(q * p for _, q, p in itens),
                 U_condicaoPagamento=76, U_status=status, U_dataCriacao=data)
        for item, quantidade, preco in itens:
            self.por('@AR_CF_LINHA', DocEntry=id, U_itemCode=item, U_quantity=quantidade, U_precoNegociado=preco)
        for tabela, chave, nome, valor in (('OSLP', 'SlpCode', 'SlpName', vendedor), ('OBPL', 'BPLId', 'BPLName', filial),
                                           ('ORDR', 'DocEntry', 'DocNum', id + 5000)):
            if tabela not in falta and not self.db.execute(f'SELECT 1 FROM {tabela} WHERE {chave} = ?', (valor,)).fetchone():
                self.por(tabela, **{chave: valor, nome: f'{tabela} {valor}'})

    def nota(self, id, contrato, total, quantidade, item='A', base=17, cancelada='N', entrega='1', estornada=0, abatido=0.0):
        self.por('OINV', DocEntry=id, TransId=id, CANCELED=cancelada, U_entrega_vf=entrega, U_venda_futura=contrato, U_vf_estornada=estornada,
                 DocTotal=total, DpmAmnt=abatido)
        self.por('INV1', DocEntry=id, ItemCode=item, Quantity=quantidade, BaseType=base)

    def devolucao(self, id, contrato, total, quantidade, item='A', base=(-1, None), saque=0.0, cancelada='N', abatido=0.0):
        self.por('ORIN', DocEntry=id, TransId=id, CANCELED=cancelada, U_venda_futura=contrato, DocTotal=total, DpmAmnt=abatido, DpmAmntSC=saque)
        self.por('RIN1', DocEntry=id, ItemCode=item, Quantity=quantidade, BaseType=base[0], BaseEntry=base[1])

    def titulo(self, id, contrato, total, pago=0.0, vence='2027-01-10', cancelado='N', status=None, ref=None):
        self.por('ODPI', DocEntry=id, U_venda_futura=contrato, CANCELED=cancelado, DocStatus=status or ('C' if pago >= total else 'O'),
                 DocTotal=total, PaidToDate=pago, DocDueDate=vence, U_TX_DocEntryRef=ref, U_TX_DocTypeRef=14 if ref else None)
        if pago:
            self.por('RCT2', DocEntry=id, DocNum=id, InvType='203', SumApplied=pago)
            self.por('ORCT', DocEntry=id, Canceled='N')

    def ler(self, sql, params):
        valores = {}
        for nome, valor in params.items():
            if isinstance(valor, list):
                sql = re.sub(rf':{nome}\b', ','.join(f':{nome}_{i}' for i in range(len(valor))), sql)
                valores.update({f'{nome}_{i}': v for i, v in enumerate(valor)})
            else:
                valores[nome] = valor
        return [dict(linha) for linha in self.db.execute(sql, valores)]

    def pagina(self, **params):
        return self.ler(LISTA, {**TODOS, **PAGINA, **params})

    def todas(self, **params):
        vistos, apos = [], {}
        while True:
            linhas = self.pagina(**params, **apos)
            vistos += [linha['DocEntry'] for linha in linhas[:20]]
            if len(linhas) < 21:
                return vistos
            apos = dict(aposContrato=linhas[19]['DocEntry'], aposData=linhas[19]['U_dataCriacao'])

    def linha(self, id):
        return next(linha for linha in self.pagina(idContrato=id))


class QuemVeOQueTest(unittest.TestCase):
    """superVendedor, vendedor e filiais sao o que cada papel mandava na lista antiga; a conta deles no Kotlin tem teste proprio."""
    PAPEIS = {
        'admin': (2147483647, -2, []), 'carteira': (-1, 3, []), 'filial': (-1, -2, [2]), 'filiais': (-1, -2, [2, 5]),
        'carteira e filial': (-1, 3, [4]), 'sem carteira nem filial': (-1, -2, []),
    }

    def setUp(self):
        self.b = Banco()
        status = ('aberto', 'entregue', 'concluido', 'cancelado')
        # datas repetidas entre contratos: o desempate e pelo numero
        for id in range(1, 121):
            self.b.contrato(id, vendedor=id % 7 - 1, filial=id % 5 + 1, cliente=f'C{id % 3}', status=status[id % 4], data=f'2026-12-{id // 9 + 1:02d}')
        self.b.contrato(200, vendedor=77, falta=('OSLP',))
        self.b.contrato(201, filial=77, falta=('OBPL',))
        self.b.contrato(202, falta=('ORDR',))
        self.b.contrato(203, itens=())

    def antiga(self, papel, status, id=-1, filial=-1, cliente='-1'):
        super_vendedor, vendedor, filiais = self.PAPEIS[papel]
        maximo = 2147483647
        return [linha['DocEntry'] for linha in self.b.ler(ACESSO_ANTIGO, dict(
            superVendedor=super_vendedor, vendedor=vendedor, filiais=filiais or [-2], idContrato=id, idContratoIsFilter=maximo if id == -1 else -1,
            filial=filial, filialIsFilter=maximo if filial == -1 else -1, cliente=cliente, clienteIsFilter='ZZZZ' if cliente == '-1' else '',
            status=status, statusIsFilter='zzzz' if status == 'todos' or id != -1 else ''))]

    def acesso(self, papel):
        super_vendedor, vendedor, filiais = self.PAPEIS[papel]
        return dict(todos=int(super_vendedor > 0), vendedor=vendedor, filiais=filiais or [-2])

    def test_cada_papel_ve_os_mesmos_contratos_na_mesma_ordem(self):
        for papel, status, filial, cliente in itertools.product(
                self.PAPEIS, ('aberto', 'entregue', 'concluido', 'cancelado', 'todos'), (-1, 2), ('-1', 'C1')):
            with self.subTest(papel=papel, status=status, filial=filial, cliente=cliente):
                esperado = self.antiga(papel, status, filial=filial, cliente=cliente)
                filtros = dict(self.acesso(papel), status=[status], filial=filial, cliente=cliente)
                self.assertEqual(esperado, self.b.todas(**filtros))
                self.assertEqual(sorted(esperado), sorted(linha['DocEntry'] for linha in self.b.ler(IDS, {**TODOS, **filtros})))
                self.assertEqual({len(esperado)} if esperado else set(), {linha['Total'] for linha in self.b.pagina(**filtros)})
        self.assertEqual(120, len(self.antiga('admin', 'todos')))
        self.assertEqual([], self.antiga('sem carteira nem filial', 'todos'))

    def test_varios_status_somam_os_de_cada_um_e_nunca_alargam_o_que_o_papel_ve(self):
        nomes = ('aberto', 'entregue', 'concluido', 'cancelado')
        for papel, quantos in itertools.product(self.PAPEIS, range(1, 5)):
            pode = self.antiga(papel, 'todos')
            for status in itertools.combinations(nomes, quantos):
                with self.subTest(papel=papel, status=status):
                    filtros = dict(self.acesso(papel), status=list(status))
                    de_cada = set().union(*(self.antiga(papel, um) for um in status))
                    visto = self.b.todas(**filtros)
                    self.assertEqual([id for id in pode if id in de_cada], visto)
                    self.assertEqual(sorted(visto), sorted(linha['DocEntry'] for linha in self.b.ler(IDS, {**TODOS, **filtros})))
                    self.assertEqual({len(visto)} if visto else set(), {linha['Total'] for linha in self.b.pagina(**filtros)})
            self.assertEqual(pode, self.b.todas(**self.acesso(papel), status=list(nomes)))

    def test_busca_por_numero_nao_abre_contrato_alheio(self):
        for papel, id in itertools.product(self.PAPEIS, range(1, 36)):
            self.assertEqual(self.antiga(papel, 'todos', id=id), self.b.todas(**self.acesso(papel), idContrato=id), (papel, id))

    def test_nenhum_filtro_novo_alarga_o_que_o_papel_ve(self):
        todos = list(range(1, 204))
        for id in range(1, 121, 2):
            self.b.titulo(id, id, 7.0, vence='2026-01-01')
        novos = [dict(vendedorFiltro=v) for v in (-1, 0, 3, 5)] + [
            dict(soDesbalanceados=1), dict(soPendentes=1), dict(soVencidos=1), dict(soProblemas=1, problemas=todos),
            dict(soDesbalanceados=1, soPendentes=1, soVencidos=1, soProblemas=1, problemas=todos, vendedorFiltro=3)]
        for papel, novo in itertools.product(self.PAPEIS, novos):
            with self.subTest(papel=papel, filtro=novo):
                pode = self.antiga(papel, 'todos')
                visto = self.b.todas(**self.acesso(papel), **novo)
                self.assertLessEqual(set(visto), set(pode))
                # o filtro tira so por ele mesmo: e a lista do admin com o filtro, dentro do que o papel ve
                self.assertEqual([id for id in self.b.todas(**novo) if id in pode], visto)
        self.assertTrue(self.b.todas(**self.acesso('carteira'), soVencidos=1))

    def test_vendedor_filtrado_estreita_a_filial(self):
        alheio = [linha for linha in self.b.pagina(**self.acesso('filial'), vendedorFiltro=5)]
        self.assertTrue(alheio)
        self.assertEqual({(5, 2)}, {(linha['U_vendedor'], linha['U_filial']) for linha in alheio})
        # quem so ve a carteira nao ve a de outro nem pedindo
        self.assertEqual([], self.b.todas(**self.acesso('carteira'), vendedorFiltro=5))

    def test_opcoes_de_vendedor_sao_as_dos_contratos_visiveis(self):
        def opcoes(papel):
            return [linha['Codigo'] for linha in self.b.ler(VENDEDORES, {**TODOS, **self.acesso(papel)})]
        self.assertEqual({-1, 0, 1, 2, 3, 4, 5}, set(opcoes('admin')))
        self.assertEqual([3], opcoes('carteira'))
        self.b.contrato(300, vendedor=40, filial=2)
        self.b.contrato(301, vendedor=41, filial=9)
        self.assertIn(40, opcoes('filial'))
        self.assertNotIn(41, opcoes('filial'))
        self.assertEqual([], opcoes('sem carteira nem filial'))


class ValoresESinaisTest(unittest.TestCase):
    def setUp(self):
        self.b = Banco()
        self.b.contrato(1, frete=20.0, itens=(('A', 10.0, 5.0), ('B', 4.0, 25.0)))

    def valores(self, id=1):
        linha = self.b.linha(id)
        return linha['Entregue'], linha['AEntregar']

    def test_sem_entrega_falta_tudo_pelo_preco_negociado_e_sem_frete(self):
        self.assertEqual((0, 150.0), self.valores())
        self.assertEqual(150.0, self.b.linha(1)['U_valorProdutos'])

    def test_entrega_conta_o_total_da_nota_e_a_quantidade(self):
        self.b.nota(10, 1, 28.0, 4.0)
        self.assertEqual((28.0, 130.0), self.valores())

    def test_nota_e_devolucao_com_adiantamento_abatido_entram_pelo_valor_bruto(self):
        self.b.contrato(745, itens=(('A', 1.0, 12655.70),))
        self.b.nota(10, 745, 0, 1.0, abatido=12655.69)
        self.assertEqual((12655.69, 0), self.valores(745))
        self.b.devolucao(20, 745, 0, 1.0, base=(13, 10), saque=12655.69, abatido=12655.69)
        self.assertEqual((0, 12655.70), self.valores(745))
        self.b.nota(30, 745, 0, 1.0, abatido=12655.69)
        self.assertEqual((12655.69, 0), self.valores(745))

    def test_devolucao_com_base_volta_para_a_entregar(self):
        self.b.nota(10, 1, 28.0, 4.0)
        self.b.devolucao(20, 1, 7.0, 1.0, base=(13, 10))
        self.assertEqual((21.0, 135.0), self.valores())

    def test_notas_que_o_botao_antigo_nao_contava(self):
        self.b.nota(10, 1, 28.0, 4.0, cancelada='Y')
        self.b.nota(11, 1, 28.0, 4.0, entrega='0')
        self.b.devolucao(20, 1, 50.0, 1.0, base=(203, 9))
        self.b.devolucao(21, 1, 50.0, 1.0, item='APROP', saque=50.0)
        self.b.devolucao(22, 1, 50.0, 1.0, cancelada='Y')
        self.assertEqual((0, 150.0), self.valores())
        # devolucao com saque mas sem o item da apropriacao conta
        self.b.devolucao(23, 1, 5.0, 1.0, saque=5.0)
        self.assertEqual(-5.0, self.valores()[0])

    def test_entrega_a_mais_nao_fica_negativa_nem_abate_outro_item(self):
        self.b.nota(10, 1, 60.0, 12.0)
        self.assertEqual((60.0, 100.0), self.valores())

    def test_item_em_duas_linhas_usa_o_preco_medio(self):
        self.b.contrato(2, itens=(('A', 10.0, 5.0), ('A', 10.0, 7.0)))
        self.b.nota(10, 2, 60.0, 10.0)
        self.assertEqual((60.0, 60.0), self.valores(2))

    def ids(self, **filtros):
        return self.b.todas(**filtros)

    def test_entrega_pendente_a_partir_de_um_decimo_de_milesimo(self):
        self.b.contrato(2)
        self.b.nota(10, 2, 50.0, 9.99995)
        self.b.contrato(3)
        self.b.nota(11, 3, 50.0, 9.9998)
        self.assertEqual([3, 1], self.ids(soPendentes=1))

    def desbalanceado(self, id=1):
        return self.b.linha(id)['Desbalanceado']

    def test_desbalanceado_compara_o_total_com_frete_e_folga_de_dez_centavos(self):
        self.assertEqual(1, self.desbalanceado())
        self.b.titulo(30, 1, 100.0)
        self.b.titulo(31, 1, 69.90)
        self.assertEqual(0, self.desbalanceado())
        self.b.titulo(32, 1, 0.21)
        self.assertEqual(1, self.desbalanceado())
        self.assertEqual([1], self.ids(soDesbalanceados=1))

    def test_adiantamento_devolvido_vale_o_que_foi_pago_e_o_credito_de_devolucao_nao_conta(self):
        self.b.titulo(30, 1, 100.0, pago=70.0)
        self.b.titulo(31, 1, 100.0)
        self.b.titulo(32, 1, 40.0, cancelado='Y')
        self.b.devolucao(20, 1, 100.0, 1.0, item='X', base=(203, 30))
        self.b.devolucao(21, 1, 0.0, 0.0, item='X')
        self.b.titulo(33, 1, 500.0, ref=21)
        self.assertEqual(0, self.desbalanceado())

    def test_cancelado_nao_entra_em_desbalanceado_entrega_pendente_nem_vencido(self):
        for id, status in ((2, 'cancelado'), (3, 'entregue')):
            self.b.contrato(id, status=status)
            self.b.titulo(id, id, 7.0, vence='2026-01-01')
        linha = self.b.linha(2)
        self.assertEqual((0, 0), (linha['Desbalanceado'], linha['Vencido']))
        for filtro in ('soDesbalanceados', 'soPendentes', 'soVencidos'):
            with self.subTest(filtro=filtro):
                self.assertEqual([], self.ids(status=['cancelado'], **{filtro: 1}))
                self.assertIn(3, self.ids(**{filtro: 1}))
                self.assertNotIn(2, self.ids(**{filtro: 1}))

    def test_cancelado_nao_tem_o_que_entregar_mas_mostra_o_que_foi_entregue(self):
        self.b.contrato(2, status='cancelado')
        self.b.nota(10, 2, 20.0, 4.0)
        self.assertEqual((20.0, None), self.valores(2))

    def test_vencido_so_com_saldo_aberto_antes_de_hoje_e_valido(self):
        def vencido(id, **titulo):
            self.b.contrato(id)
            self.b.titulo(id, id, 50.0, **titulo)
            return self.b.linha(id)['Vencido']
        self.assertEqual(1, vencido(40, vence='2026-12-29'))
        self.assertEqual(1, vencido(41, vence='2026-12-29', pago=20.0))
        self.assertEqual(0, vencido(42, vence='2026-12-30'))
        self.assertEqual(0, vencido(43, vence='2026-12-29', pago=50.0))
        self.assertEqual(0, vencido(44, vence='2026-12-29', cancelado='Y'))
        self.b.devolucao(20, 40, 50.0, 1.0, item='X', base=(203, 40))
        self.assertEqual([41], self.ids(soVencidos=1))

    def test_filtros_juntos_exigem_todos(self):
        self.b.contrato(2)
        self.b.titulo(30, 1, 10.0, vence='2026-01-01')
        self.assertEqual([2, 1], self.ids(soDesbalanceados=1))
        self.assertEqual([1], self.ids(soDesbalanceados=1, soVencidos=1, soPendentes=1))
        self.assertEqual([2], self.ids(soDesbalanceados=1, soProblemas=1, problemas=[2]))


class ResumoTest(unittest.TestCase):
    """As colunas do resumo do contrato aberto (ContratosListaService.resumo): a mesma linha da lista."""
    def setUp(self):
        self.b = Banco()
        self.b.contrato(1, frete=20.0, itens=(('A', 10.0, 5.0), ('B', 4.0, 25.0)))

    def valores(self, *campos, id=1):
        linha = self.b.linha(id)
        return tuple(round(v, 2) if isinstance(v, float) else v for v in (linha[c] for c in campos))

    def frete(self, tabela, documento, valor, negociado=None, codigo=1):
        self.b.por(tabela, DocEntry=documento, ExpnsCode=codigo, LineTotal=valor, U_frete_negociado=negociado)

    def test_falta_sobra_e_folga(self):
        self.assertEqual((170.0, 170.0, 0, 1), self.valores('TotalContrato', 'Diferenca', 'Adiantamentos', 'Desbalanceado'))
        self.b.titulo(30, 1, 169.90)
        self.assertEqual((0.1, 169.9, 0), self.valores('Diferenca', 'Adiantamentos', 'Desbalanceado'))
        self.b.titulo(31, 1, 50.10)
        self.assertEqual((-50.0, 220.0, 1), self.valores('Diferenca', 'Adiantamentos', 'Desbalanceado'))

    def test_recebido_e_so_do_que_conta_em_adiantamentos(self):
        self.b.titulo(30, 1, 100.0, pago=70.0)
        self.assertEqual((100.0, 70.0), self.valores('Adiantamentos', 'Recebido'))
        # devolvido: conta o que foi pago; cancelado e credito de devolucao: nada
        self.b.devolucao(20, 1, 100.0, 1.0, item='X', base=(203, 30))
        self.assertEqual((70.0, 70.0), self.valores('Adiantamentos', 'Recebido'))
        self.b.devolucao(21, 1, 0.0, 0.0, item='X')
        self.b.titulo(31, 1, 500.0, pago=500.0, ref=21)
        self.b.titulo(32, 1, 40.0, cancelado='Y', status='C')
        self.assertEqual((70.0, 70.0), self.valores('Adiantamentos', 'Recebido'))
        # fechado por conciliacao, sem recebimento, esta pago
        self.b.titulo(33, 1, 30.0, status='C')
        self.assertEqual((100.0, 100.0), self.valores('Adiantamentos', 'Recebido'))

    def test_frete_a_entregar_e_o_do_contrato_menos_o_ja_cobrado(self):
        self.assertEqual((20.0,), self.valores('FreteAEntregar'))
        self.b.nota(10, 1, 28.0, 4.0)
        self.frete('INV3', 10, 8.0)
        self.frete('INV3', 10, 99.0, codigo=5)
        self.assertEqual((28.0, 130.0, 12.0, 170.0), self.valores('Entregue', 'AEntregar', 'FreteAEntregar', 'TotalContrato'))
        self.b.devolucao(20, 1, 7.0, 1.0, base=(13, 10))
        self.frete('RIN3', 20, 2.0)
        self.assertEqual((21.0, 135.0, 14.0), self.valores('Entregue', 'AEntregar', 'FreteAEntregar'))

    def test_frete_com_icms_desonerado_vale_o_negociado(self):
        self.b.nota(10, 1, 28.0, 4.0)
        self.frete('INV3', 10, 9.88, negociado=8.0)
        self.assertEqual((12.0,), self.valores('FreteAEntregar'))

    def test_frete_de_documento_que_nao_e_entrega_nao_conta(self):
        self.b.nota(10, 1, 28.0, 4.0, cancelada='Y')
        self.b.nota(11, 1, 28.0, 4.0, entrega='0')
        self.b.devolucao(20, 1, 50.0, 1.0, base=(203, 9))
        for tabela, documento in (('INV3', 10), ('INV3', 11), ('RIN3', 20)):
            self.frete(tabela, documento, 8.0)
        self.assertEqual((20.0,), self.valores('FreteAEntregar'))

    def test_sem_nada_a_entregar_ou_com_frete_a_mais_nao_ha_frete_a_entregar(self):
        self.b.nota(10, 1, 50.0, 10.0)
        self.frete('INV3', 10, 25.0)
        self.assertEqual((100.0, 0), self.valores('AEntregar', 'FreteAEntregar'))
        self.b.contrato(2, frete=20.0)
        self.b.nota(11, 2, 50.0, 10.0)
        self.assertEqual((0, 0), self.valores('AEntregar', 'FreteAEntregar', id=2))

    def test_cancelado_nao_tem_o_que_entregar_nem_desbalanceia(self):
        self.b.contrato(2, status='cancelado', frete=20.0)
        self.assertEqual((None, None, 0), self.valores('AEntregar', 'FreteAEntregar', 'Desbalanceado', id=2))

    def test_um_contrato_so_da_a_mesma_linha_da_lista(self):
        for id in range(2, 6):
            self.b.contrato(id, frete=id * 3.0)
            self.b.nota(id * 10, id, 12.0, 2.0)
            self.frete('INV3', id * 10, 2.0)
            self.b.titulo(id, id, 40.0, pago=15.0)
        for linha in self.b.pagina():
            self.assertEqual({**linha, 'Total': 1}, self.b.linha(linha['DocEntry']))


class PaginasTest(unittest.TestCase):
    def test_contrato_criado_entre_uma_pagina_e_outra_nao_repete_nem_esconde(self):
        b = Banco()
        for id in range(1, 46):
            b.contrato(id, data='2026-12-01')
        primeira = b.pagina()
        self.assertEqual((21, 45), (len(primeira), primeira[0]['Total']))
        b.contrato(99, data='2026-12-02')
        ultimo = primeira[19]
        segunda = b.pagina(aposContrato=ultimo['DocEntry'], aposData=ultimo['U_dataCriacao'])
        self.assertEqual(list(range(25, 4, -1)), [linha['DocEntry'] for linha in segunda])
        self.assertEqual(46, segunda[0]['Total'])


if __name__ == '__main__':
    unittest.main()
