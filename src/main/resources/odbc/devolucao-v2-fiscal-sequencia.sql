-- Sequencia que o SAP usa sozinho na devolucao (objeto 14) de cada filial, modelo 39 (NF-e).
SELECT N."SeqCode", N."SeriesStr"
FROM NFN2 P
JOIN NFN1 N ON N."SeqCode" = P."SeqCode"
WHERE P."ObjectCode" = '14' AND N."Model" = '39' AND N."Locked" = 'N' AND N."BPLId" = :filial
