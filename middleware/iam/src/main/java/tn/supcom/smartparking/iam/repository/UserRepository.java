package tn.supcom.smartparking.iam.repository;

import java.util.List;
import java.util.Optional;
import tn.supcom.smartparking.iam.exceptions.IamException;
import tn.supcom.smartparking.iam.model.Role;
import tn.supcom.smartparking.iam.model.User;

/** Accès aux comptes (collection MongoDB {@code users}). */
public interface UserRepository {

    /** L'email doit déjà être normalisé. */
    Optional<User> findByEmail(String email);

    /** Identifiant de l'API (« u_ » + ObjectId) ; vide s'il est mal formé ou inconnu. */
    Optional<User> findById(String id);

    /**
     * Crée le compte (actif).
     *
     * @throws IamException 409 {@code email_already_exists} si l'email est déjà pris
     */
    User create(String name, String email, String passwordHash, Role role);

    /** Remplace l'empreinte du mot de passe (re-hachage avec de nouveaux paramètres). */
    void updatePasswordHash(String id, String passwordHash);

    /**
     * Les comptes, du plus récent au plus ancien (contrat §2.11, {@code GET /api/users}).
     *
     * @param role   ne garder que ce rôle ; null = tous
     * @param active ne garder que les comptes actifs (true) ou désactivés (false) ; null = tous
     */
    List<User> findAll(Role role, Boolean active);

    /**
     * Modifie un compte (contrat §2.11, {@code PATCH /api/users/{id}}). Un paramètre null laisse
     * le champ inchangé ; l'email et le mot de passe ne se modifient pas par cette route.
     *
     * @return le compte modifié, vide si l'identifiant est inconnu ou mal formé
     */
    Optional<User> update(String id, String name, Role role, Boolean active);
}
