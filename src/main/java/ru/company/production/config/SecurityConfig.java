package ru.company.production.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import ru.company.production.repository.UserRepository;

@Configuration
@RequiredArgsConstructor
public class SecurityConfig {

    private final UserRepository userRepository;
    private final DepartmentAuthenticationSuccessHandler successHandler;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public UserDetailsService userDetailsService() {
        return username -> userRepository
                .findByUsernameIgnoreCase(username)
                .map(appUser -> User.builder()
                        .username(appUser.getUsername())
                        .password(appUser.getPasswordHash())
                        .roles(appUser.getRole().name())
                        .disabled(!appUser.isActive())
                        .build())
                .orElseThrow(() ->
                        new UsernameNotFoundException(
                                "Пользователь не найден: " + username
                        )
                );
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http)
            throws Exception {

        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/login",
                                "/error",
                                "/favicon.ico",
                                "/css/**",
                                "/js/**",
                                "/images/**",
                                "/webjars/**"
                        ).permitAll()
                        /*
                         * Стили и скрипты разделов: общие правила
                         * (см. docs/security-access.md, разделы 2–3).
                         */
                        .requestMatchers("/*/css/**", "/*/js/**")
                        .permitAll()
                        .requestMatchers("/admin", "/admin/**")
                        .hasRole("ADMIN")
                        .requestMatchers("/my-operations",
                                "/my-operations/**")
                        .authenticated()
                        /*
                         * Распределение работ: см. docs/security-access.md,
                         * раздел 4.
                         */
                        .requestMatchers(
                                "/workshop/distribution",
                                "/workshop/distribution/**"
                        )
                        .hasAnyRole(AccessRoles.DISTRIBUTION_MANAGERS)
                        /*
                         * Сотрудники, операции, календарь: раздел 5.
                         *
                         * Набор шире UNIT_MANAGERS: сюда входит
                         * руководитель службы качества, которому эти
                         * разделы открыты его собственной службой.
                         */
                        .requestMatchers(
                                HttpMethod.GET,
                                "/workshop/staff",
                                "/workshop/staff/**",
                                "/workshop/operations",
                                "/workshop/operations/**",
                                "/workshop/calendar",
                                "/workshop/calendar/**"
                        )
                        .hasAnyRole(AccessRoles.UNIT_SECTIONS)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/workshop/staff",
                                "/workshop/staff/**",
                                "/workshop/operations",
                                "/workshop/operations/**",
                                "/workshop/calendar",
                                "/workshop/calendar/**"
                        )
                        .hasAnyRole(AccessRoles.UNIT_SECTIONS)
                        /*
                         * Полный цеховой модуль: раздел 6.
                         */
                        .requestMatchers("/workshop", "/workshop/**")
                        .hasAnyRole(AccessRoles.UNIT_MANAGERS)
                        /*
                         * Статистика производительности и работа без плана
                         * — подразделение цехового модуля.
                         */
                        .requestMatchers(
                                HttpMethod.GET,
                                "/workshop/productivity",
                                "/workshop/productivity/**",
                                "/workshop/without-plan",
                                "/workshop/without-plan/**"
                        )
                        .hasAnyRole(AccessRoles.UNIT_MANAGERS)
                        .requestMatchers(
                                HttpMethod.POST,
                                "/workshop/productivity",
                                "/workshop/productivity/**",
                                "/workshop/without-plan",
                                "/workshop/without-plan/**"
                        )
                        .hasAnyRole(AccessRoles.UNIT_MANAGERS)
                        /*
                         * Склад: раздел 7.
                         *
                         * Отбраковка позиции открыта и руководителям
                         * складов: общее правило пускает только
                         * исполнителей, а заявку на брак оформляет и
                         * руководитель — поэтому у раздела своё
                         * правило, стоящее ПЕРЕД отсылкой ко всему
                         * модулю (Spring применяет первое совпадение).
                         */
                        .requestMatchers(
                                "/warehouse/scrap",
                                "/warehouse/scrap/**"
                        )
                        .hasAnyRole(AccessRoles.WAREHOUSE_SCRAP_STAFF)
                        /*
                         * Склад готовой продукции: свой раздел у СГП.
                         *
                         * Правило стоит ПЕРЕД общим для /warehouse/**:
                         * общее пускает только кладовщиков
                         * полуфабрикатов и комплектации, а пункты
                         * «Позиции на складе», «Выдача в состав ЗП»,
                         * «Выдача прибора под систему» и «Перемещение
                         * на СГП» открыты руководителю и исполнителю
                         * СГП. Без этой отсылки их меню вело бы в 403.
                         */
                        .requestMatchers(
                                "/warehouse/sgp",
                                "/warehouse/sgp/**"
                        )
                        .hasAnyRole(AccessRoles.SGP_STAFF)
                        /*
                         * Инвентаризация склада: раздел «Приборы» открыт
                         * и складу ГП, и складам полуфабрикатов и
                         * комплектации. Правило стоит ПЕРЕД общим для
                         * /warehouse/**: общее пускает только кладовщиков
                         * полуфабрикатов и комплектации, а приборы на СГП
                         * вносит и его исполнитель. Корень подменю
                         * открыт затем же — он отсылает к первому
                         * доступному разделу. «Ячейки» и «Подсборки» остаются
                         * под общим правилом: на СГП их не вносят.
                         */
                        .requestMatchers(
                                "/warehouse/inventory",
                                "/warehouse/inventory/",
                                "/warehouse/inventory/devices",
                                "/warehouse/inventory/devices/**"
                        )
                        .hasAnyRole(AccessRoles.WAREHOUSE_INVENTORY)
                        .requestMatchers("/warehouse", "/warehouse/**")
                        .hasAnyRole(AccessRoles.WAREHOUSE_EXECUTORS)
                        /*
                         * Бюро входного контроля: раздел 8.
                         */
                        /*
                         * Журнал входного контроля комплектующих.
                         *
                         * Правило стоит ПЕРЕД общим для
                         * /input-control/**: ниже POST бюро закрыт
                         * ролью BVK_EXECUTOR, а журнал ведут обе роли
                         * бюро, и мастер обязан вносить и править
                         * строки наравне с контролёром. Порядок
                         * важен: Spring применяет первое совпавшее
                         * правило, поэтому отсылка к журналу должна
                         * читаться раньше отсылки ко всему модулю.
                         *
                         * Начальник службы качества включён в набор:
                         * журнал стоит пунктом в меню модуля, и для
                         * него, как и для мастера бюро, ссылка не
                         * должна вести на 403.
                         *
                         * Раздел не трогает партии и изолятор, поэтому
                         * ограничение на исполнителя здесь не нужна:
                         * строка журнала — запись о количестве, а не
                         * решение по ячейке.
                         */
                        .requestMatchers(
                                "/input-control/components",
                                "/input-control/components/**")
                        .hasAnyRole(AccessRoles.INPUT_CONTROL_DECIDERS)
                        /*
                         * Карточка партии: список прихода, сама карточка,
                         * «взять в работу», «провести контроль» и
                         * «сохранить и завершить проверку».
                         *
                         * Открыто всем, кто вправе решать по партии
                         * (BVK_STAFF и начальник службы качества), а не
                         * только исполнителю бюро: проверку закрывает тот,
                         * кто её ведёт в данный момент, и владельцем
                         * карточки считается именно он (см. docs, раздел 8).
                         *
                         * Правило стоит перед общими для /input-control/**:
                         * Spring применяет первое совпавшее, поэтому и GET,
                         * и POST карточки должны читаться раньше отсылки
                         * ко всему модулю. Остальные разделы бюро (изолятор,
                         * возвраты, комплектование) остаются как были.
                         */
                        .requestMatchers(
                                "/input-control/control",
                                "/input-control/control/**")
                        .hasAnyRole(AccessRoles.INPUT_CONTROL_DECIDERS)
                        /*
                         * Возврат позиции в изолятор брака.
                         *
                         * Правило стоит ПЕРЕД общими для
                         * /input-control/**: ниже POST закрыт ролью
                         * BVK_EXECUTOR, а возврат — решение по номеру,
                         * которое вправе вынести и руководитель бюро.
                         * Spring применяет первое совпадение, поэтому
                         * отсылка к разделу обязана читаться раньше
                         * отсылки ко всему модулю.
                         */
                        .requestMatchers(
                                "/input-control/quarantine-return",
                                "/input-control/quarantine-return/**")
                        .hasAnyRole(AccessRoles.INPUT_CONTROL_DECIDERS)
                        /*
                         * Чтение остальных реестров бюро: сводка, возвраты,
                         * изолятор. Тот же набор, что решает по партиям:
                         * начальник службы качества видит те же пункты
                         * меню, что мастер БВК (docs, разделы 8 и 9), и
                         * ссылка обязана открываться, а не вести на 403.
                         *
                         * Журнал комплектующих правило не затрагивает:
                         * отсылка к нему стоит выше и остаётся ведением
                         * бюро.
                         */
                        .requestMatchers(
                                HttpMethod.GET,
                                "/input-control",
                                "/input-control/**"
                        )
                        .hasAnyRole(AccessRoles.INPUT_CONTROL_DECIDERS)
                        .requestMatchers("/input-control",
                                "/input-control/**")
                        .hasRole("BVK_EXECUTOR")
                        /*
                         * Служба качества: раздел 9.
                         */
                        .requestMatchers("/quality", "/quality/**")
                        .hasRole("SK_GENERAL")
                        /*
                         * Заявки на отбраковку: раздел 10.
                         *
                         * Чтение — шире, чем решение: начальник службы
                         * качества читает ту же очередь, что мастера
                         * бюро, потому что его меню повторяет их меню
                         * (docs, раздел 9). Проводит заявку по-прежнему
                         * исполнитель бюро.
                         */
                        .requestMatchers(
                                HttpMethod.GET,
                                "/pending-defects",
                                "/pending-defects/**")
                        .hasAnyRole(AccessRoles.DEFECT_REQUEST_READERS)
                        .requestMatchers("/pending-defects",
                                "/pending-defects/**")
                        .hasAnyRole(AccessRoles.DEFECT_REQUEST_STAFF)
                        /*
                         * Бюро технического контроля: раздел 11.
                         *
                         * Собственный адрес нужен потому, что реестры
                         * партий (входной контроль, изолятор, возврат)
                         * закрываются ролью BVK_EXECUTOR, и общая
                         * ссылка на /input-control/** привела бы
                         * контролёра БТК к 403. Комплектование
                         * ремонтных ЗНП — единственный раздел, который
                         * БТК ведёт у себя: остальная работа
                         * (операции, распределение, отбраковка) живёт в
                         * цеховом модуле и в «Мои операции».
                         *
                         * POST открыт обеим ролям бюро: состав заказа
                         * проводит исполнитель, а руководитель бюро
                         * закрывает заказ за того, кто вёл его в этот
                         * день (см. RepairKittingOperationService).
                         *
                         * Чтение реестра открыто и начальнику службы
                         * качества: пункт «Комплектование на ремонт»
                         * есть в меню мастеров обоих бюро, и то же меню
                         * он ведёт сам (docs, раздел 11).
                         */
                        .requestMatchers(
                                HttpMethod.GET,
                                "/technical-control",
                                "/technical-control/**")
                        .hasAnyRole(AccessRoles.BTK_REGISTRY_READERS)
                        .requestMatchers("/technical-control",
                                "/technical-control/**")
                        .hasAnyRole(AccessRoles.BTK_STAFF)
                        .anyRequest().authenticated()
                )
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/login")
                        .successHandler(successHandler)
                        .failureUrl("/login?error")
                        .permitAll()
                )
                .rememberMe(remember -> remember
                        .rememberMeParameter("remember-me")
                        .tokenValiditySeconds(14 * 24 * 60 * 60)
                )
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/login?logout")
                        .invalidateHttpSession(true)
                        .clearAuthentication(true)
                        .deleteCookies("JSESSIONID", "remember-me")
                        .permitAll()
                );

        return http.build();
    }
}
