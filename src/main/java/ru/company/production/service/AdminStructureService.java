package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.entity.ProductionService;
import ru.company.production.repository.OrganizationUnitRepository;
import ru.company.production.repository.ProductionServiceRepository;

import java.util.List;
import java.util.Locale;

/**
 * Справочник служб и подразделений для раздела «Службы и отделы».
 */
@Service
@RequiredArgsConstructor
public class AdminStructureService {

    private final ProductionServiceRepository serviceRepository;
    private final OrganizationUnitRepository unitRepository;

    @Transactional(readOnly = true)
    public List<ProductionService> services() {
        return serviceRepository.findAllByOrderByNameAsc();
    }

    @Transactional(readOnly = true)
    public List<OrganizationUnit> units() {
        return unitRepository.findAllByOrderByNameAsc();
    }

    @Transactional
    public ProductionService createService(String code, String name) {
        String normalizedCode = normalizeCode(code, "Укажите код службы", 20);
        String trimmedName = normalizeName(name, "Укажите название службы");

        if (serviceRepository.existsByCodeIgnoreCase(normalizedCode)) {
            throw new IllegalArgumentException(
                    "Служба с кодом «" + normalizedCode + "» уже существует"
            );
        }

        if (serviceRepository.existsByNameIgnoreCase(trimmedName)) {
            throw new IllegalArgumentException(
                    "Служба с названием «" + trimmedName + "» уже существует"
            );
        }

        ProductionService service = new ProductionService();
        service.setCode(normalizedCode);
        service.setName(trimmedName);
        service.setActive(true);

        return serviceRepository.save(service);
    }

    @Transactional
    public void toggleService(Long id) {
        ProductionService service = serviceRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Служба не найдена"
                ));

        service.setActive(!service.isActive());
        serviceRepository.save(service);
    }

    @Transactional
    public OrganizationUnit createUnit(
            String code,
            String name,
            Long serviceId
    ) {
        String normalizedCode = normalizeCode(code, "Укажите код отдела", 50);
        String trimmedName = normalizeName(name, "Укажите название отдела");

        if (serviceId == null) {
            throw new IllegalArgumentException("Выберите службу");
        }

        ProductionService service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Служба не найдена"
                ));

        if (!service.isActive()) {
            throw new IllegalArgumentException(
                    "Нельзя добавить отдел в неактивную службу"
            );
        }

        if (unitRepository.existsByCodeIgnoreCase(normalizedCode)) {
            throw new IllegalArgumentException(
                    "Отдел с кодом «" + normalizedCode + "» уже существует"
            );
        }

        if (unitRepository.existsByServiceAndNameIgnoreCase(
                service,
                trimmedName
        )) {
            throw new IllegalArgumentException(
                    "В службе «" + service.getName()
                            + "» уже есть отдел «" + trimmedName + "»"
            );
        }

        OrganizationUnit unit = new OrganizationUnit();
        unit.setCode(normalizedCode);
        unit.setName(trimmedName);
        unit.setService(service);
        unit.setActive(true);

        return unitRepository.save(unit);
    }

    @Transactional
    public void toggleUnit(Long id) {
        OrganizationUnit unit = unitRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Отдел не найден"
                ));

        unit.setActive(!unit.isActive());
        unitRepository.save(unit);
    }

    private String normalizeCode(
            String value,
            String emptyMessage,
            int maxLength
    ) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(emptyMessage);
        }

        String code = value.trim()
                .toUpperCase(Locale.ROOT)
                .replaceAll("\\s+", "_")
                .replaceAll("[^A-Z0-9_\\-А-ЯЁ]", "");

        if (code.isBlank()) {
            throw new IllegalArgumentException(
                    "Код должен содержать буквы или цифры"
            );
        }

        if (code.length() > maxLength) {
            throw new IllegalArgumentException(
                    "Код не должен превышать " + maxLength + " символов"
            );
        }

        return code;
    }

    private String normalizeName(String value, String emptyMessage) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(emptyMessage);
        }

        String name = value.trim();

        if (name.length() > 255) {
            throw new IllegalArgumentException(
                    "Название не должно превышать 255 символов"
            );
        }

        return name;
    }
}
