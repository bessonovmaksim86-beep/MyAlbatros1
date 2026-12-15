package ru.company.production.repository;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.Role;
import ru.company.production.entity.RoleUser;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<AppUser, Long> {

    Optional<AppUser> findByUsernameIgnoreCase(String username);

    /*
     * Учётная запись вместе со службой и подразделением. Модулю цеха
     * границы читает WorkshopStaffService уже после закрытия сессии
     * (open-in-view отключён), поэтому связи нужны загруженными сразу.
     */
    @EntityGraph(
            attributePaths = {
                    "service",
                    "organizationUnit",
                    "customRole"
            }
    )
    Optional<AppUser> findWithUnitsByUsernameIgnoreCase(String username);

    @EntityGraph(
            attributePaths = {
                    "service",
                    "organizationUnit",
                    "customRole"
            }
    )
    Optional<AppUser> findWithUnitsById(Long id);

    boolean existsByUsernameIgnoreCase(String username);

    long countByRole(Role role);

    long countByCustomRoleId(Long customRoleId);

    /**
     * Активных администраторов: отключённая учётная запись доступ
     * к консоли уже не даёт, поэтому считать нужно только действующие.
     */
    long countByRoleAndActiveTrue(Role role);

    /*
     * Служба и подразделение загружаются сразу, потому что
     * open-in-view отключён и страница администраторов
     * отображается уже вне сессии Hibernate.
     */
    @EntityGraph(
            attributePaths = {
                    "service",
                    "organizationUnit",
                    "customRole"
            }
    )
    List<AppUser> findAllByOrderByFullNameAscUsernameAsc();

    /*
     * Сотрудники подразделения — список цеха для руководителя.
     * ФИО может не заполняться, поэтому сортировка идёт и по логину.
     */
    List<AppUser> findByOrganizationUnitIdAndActiveTrueOrderByFullNameAscUsernameAsc(
            Long organizationUnitId
    );

    /*
     * Сотрудники по списку подразделений: руководитель службы качества
     * отвечает за БТК и БВК разом, и выборка одного подразделения
     * показала бы ему половину его людей.
     */
    List<AppUser> findByOrganizationUnitIdInAndActiveTrueOrderByFullNameAscUsernameAsc(
            List<Long> organizationUnitIds
    );

    /**
     * Сотрудники по роли: резервный список цеха, когда у руководителя
     * подразделение в справочнике не заполнено.
     */
    List<AppUser> findByRoleAndActiveTrueOrderByFullNameAscUsernameAsc(
            Role role
    );

    /**
     * Действующие сотрудники нескольких ролей одним запросом.
     *
     * Нужен списку исполнителей службы качества: журнал комплектующих
     * подписывают роли обоих бюро (БВК и БТК), и четыре отдельных
     * обращения к базе ради одного выпадающего списка были бы
     * потеряны. Отключённые учётные записи в список не попадают:
     * подпись строки журнала обязана вести действующего сотрудника.
     */
    List<AppUser> findByRoleInAndActiveTrueOrderByFullNameAscUsernameAsc(
            List<Role> roles
    );

    /*
     * Все действующие сотрудники предприятия: нерабочие дни задаёт
     * администратор разом на всех, поэтому выборка без границы цеха.
     */
    List<AppUser> findByActiveTrueOrderByFullNameAscUsernameAsc();

    /*
     * Действующие руководители службы. Нужны расчёту графика: работу в
     * подразделениях-пулах (склады, бюро контроля, метрология) выполняет
     * любой сотрудник отдела, а мощность этапа считается по всем людям
     * отдела и по руководителю его службы — руководитель службы качества
     * закрывает operation и БТК, и БВК, поэтому он берётся по службе,
     * а не по подразделению.
     */
    List<AppUser> findByServiceIdAndRoleUserAndActiveTrueOrderByFullNameAscUsernameAsc(
            Long serviceId,
            RoleUser roleUser
    );
}
