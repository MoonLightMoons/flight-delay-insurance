-- 只使用语句内样本。21 号案件有两次更正，22 已是最新版，23 仅有一个版本。预期 1、21、1。
WITH flight_operation_log(event_id,flight_id,version) AS (
 SELECT 1,101,1 UNION ALL SELECT 2,101,2 UNION ALL SELECT 3,101,3 UNION ALL SELECT 4,102,1
), insurance_policy(policy_id,flight_id) AS (
 SELECT 11,101 UNION ALL SELECT 12,101 UNION ALL SELECT 13,102
), insurance_claim(claim_id,policy_id,event_id,status) AS (
 SELECT 21,11,1,'PAID' UNION ALL SELECT 22,12,3,'PAID' UNION ALL SELECT 23,13,4,'REJECTED'
)
SELECT COUNT(*) hits,MIN(c.claim_id) first_claim,SUM(c.status='PAID' AND c.policy_id=11) filtered
FROM (SELECT flight_id,MAX(version) latest FROM flight_operation_log GROUP BY flight_id HAVING COUNT(*)>1) v
STRAIGHT_JOIN insurance_policy p ON p.flight_id=v.flight_id
STRAIGHT_JOIN insurance_claim c ON c.policy_id=p.policy_id
STRAIGHT_JOIN flight_operation_log old_event ON old_event.event_id=c.event_id
WHERE v.latest>old_event.version;
