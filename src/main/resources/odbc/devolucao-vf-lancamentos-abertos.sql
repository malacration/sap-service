-- Lancamentos ainda em aberto (BalDue > 0) de uma entrega de venda futura devolvida: a propria NF,
-- a reclassificacao VFET e a reversao VFDV de cada devolucao. :nota = OINV.DocEntry da entrega.
--
-- Caso 75259: devolucao parcial concilia NF x devolucao so no valor devolvido. A sobra da NF fica
-- aberta e vencida (trava o cliente) e VFET x VFDV ficam abertos nos dois ramos (cliente e conta
-- controle). O ConciliacaoDevolucaoVf monta as reconciliacoes a partir destas linhas.
--
-- VFET e VFDV so entram se forem do mesmo contrato (memo) e da mesma filial da nota: DocNum se
-- repete entre series e filiais. VFEC (ja apropriada) fica de fora: tem fluxo proprio.
-- Saldo zerado nao volta, o que cobre o retry do schedule e o VFET estornado.
--
-- Perna 'DEV_PENDENTE': devolucao ativa da nota que o estorno() ainda nao tratou
-- (U_conciliar_automatico = '1'). Uma linha por devolucao, TransId = DocEntry da devolucao, sem saldo.
-- Enquanto existir, a apropriacao do adiantamento espera: a NF pode ja estar fechada pela devolucao
-- sem o VFDV lancado, ou so metade das conciliacoes gravadas.
-- Perna 'NF_AMBIGUA': uma linha, sem saldo, quando mais de uma NF (inclusive cancelada, o VFET dela pode seguir aberto) tem o mesmo DocNum, contrato e
-- filial da entrega (series diferentes). O VFET e achado por esses tres campos e poderia ser de outra NF.
-- Cada (TransId, LineId) das pernas de lancamento aparece uma vez (a devolucao entra por EXISTS).
SELECT 'NF' AS "Origem", j."TransId" AS "TransId", j."Line_ID" AS "LineId", j."ShortName" AS "ShortName",
       j."Account" AS "Account", j."BalDueDeb" AS "BalDueDeb", j."BalDueCred" AS "BalDueCred"
FROM OINV n
JOIN JDT1 j ON j."TransId" = n."TransId" AND j."ShortName" = n."CardCode"
WHERE n."DocEntry" = :nota
  AND (j."BalDueDeb" > 0 OR j."BalDueCred" > 0)
UNION ALL
SELECT 'VFET', j."TransId", j."Line_ID", j."ShortName", j."Account", j."BalDueDeb", j."BalDueCred"
FROM OINV n
JOIN OJDT o ON o."TransCode" = 'VFET'
  AND o."Ref1" = TO_NVARCHAR(n."DocNum")
  AND o."Memo" LIKE '%[' || TO_NVARCHAR(n."U_venda_futura") || ']%'
JOIN JDT1 j ON j."TransId" = o."TransId" AND j."BPLId" = n."BPLId" AND j."ShortName" = n."CardCode"
WHERE n."DocEntry" = :nota
  AND (j."BalDueDeb" > 0 OR j."BalDueCred" > 0)
UNION ALL
SELECT 'VFDV', j."TransId", j."Line_ID", j."ShortName", j."Account", j."BalDueDeb", j."BalDueCred"
FROM OINV n
JOIN OJDT o ON o."TransCode" = 'VFDV'
  AND o."Memo" LIKE '%[' || TO_NVARCHAR(n."U_venda_futura") || ']%'
  AND EXISTS (
    SELECT 1 FROM ORIN r
    WHERE r."CANCELED" = 'N'
      AND TO_NVARCHAR(r."DocNum") = o."Ref1"
      AND EXISTS (SELECT 1 FROM RIN1 d WHERE d."DocEntry" = r."DocEntry" AND d."BaseType" = 13 AND d."BaseEntry" = :nota))
JOIN JDT1 j ON j."TransId" = o."TransId" AND j."BPLId" = n."BPLId" AND j."ShortName" = n."CardCode"
WHERE n."DocEntry" = :nota
  AND (j."BalDueDeb" > 0 OR j."BalDueCred" > 0)
UNION ALL
SELECT 'DEV_PENDENTE', r."DocEntry", 0, n."CardCode", '', 0, 0
FROM OINV n
JOIN ORIN r ON r."CANCELED" = 'N' AND r."U_conciliar_automatico" = '1'
WHERE n."DocEntry" = :nota
  AND EXISTS (SELECT 1 FROM RIN1 d WHERE d."DocEntry" = r."DocEntry" AND d."BaseType" = 13 AND d."BaseEntry" = :nota)
UNION ALL
SELECT 'NF_AMBIGUA', n."DocEntry", 0, n."CardCode", '', 0, 0
FROM OINV n
WHERE n."DocEntry" = :nota
  AND (SELECT COUNT(*) FROM OINV o
       WHERE o."DocNum" = n."DocNum" AND o."U_venda_futura" = n."U_venda_futura"
         AND o."BPLId" = n."BPLId") > 1
