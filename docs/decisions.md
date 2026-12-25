# Décisions

Les décisions importantes du projet : date, décision, raison (voir `docs/repartition_travail.md`, §2.7).
Un changement de contrat demande l'accord des trois.

---

## 2026-12-19 — Les jetons des comptes désactivés sont refusés à chaque requête

**Décision.** Un filtre JAX-RS (`ActiveAccountFilter`, module `api`) relit le compte en base à chaque
requête authentifiée et refuse le jeton si le compte n'existe plus, est désactivé, ou si son rôle ne
correspond plus à celui écrit dans le jeton.

**Raison.** Le contrat §2.11 exige qu'un compte désactivé voie « ses jetons en cours refusés ». Or les
jetons durent une heure et il n'existe pas de jeton de rafraîchissement : sans ce filtre,
`PATCH /api/users/{id} {"active": false}` laissait le compte fonctionner jusqu'à l'expiration, et un
exploitant rétrogradé gardait ses droits d'exploitation pendant le même temps. MicroProfile JWT ne
vérifie que la signature et `exp` ; il ne lit jamais la base.

**Conséquence.** Une lecture indexée de la collection `users` par requête authentifiée. Si cela devient
coûteux, la parade est un cache court dans le filtre, pas la suppression de la vérification.

**Codes renvoyés.** `403 account_disabled` pour un compte désactivé ; `401 unauthenticated` si le compte
a disparu ou si le rôle a changé (la PWA redemande une connexion).
