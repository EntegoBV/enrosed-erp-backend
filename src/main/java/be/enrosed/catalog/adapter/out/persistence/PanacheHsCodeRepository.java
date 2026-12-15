package be.enrosed.catalog.adapter.out.persistence;

import be.enrosed.catalog.application.port.out.HsCodeRepository;
import be.enrosed.catalog.domain.HsCode;
import be.enrosed.shared.http.RequestReads;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@ApplicationScoped
public class PanacheHsCodeRepository implements HsCodeRepository {

    private final CatalogDaos.HsCodes dao;
    @jakarta.inject.Inject jakarta.enterprise.inject.Instance<be.enrosed.shared.http.RequestReads> reads;

    public PanacheHsCodeRepository(CatalogDaos.HsCodes dao) {
        this.dao = dao;
    }

    @Override
    public List<HsCode> findAll() {
        return dao.listAll().stream().map(CatalogMapper::toDomain).toList();
    }

    @Override
    public Optional<HsCode> findByCode(String code) {
        /* A list of containers asks the same few codes for every line: one read of the small table per request. */
        if (code != null && RequestReads.many(reads, "hs-codes", code, 1)) {
            return Optional.ofNullable(RequestReads.once(reads, "hs-codes", () -> findAll().stream()
                    .filter(row -> row.code() != null)
                    .collect(Collectors.toMap(HsCode::code, row -> row, (first, second) -> first))).get(code));
        }
        return RequestReads.once(reads, "hs-code:" + code,
                () -> dao.find("code", code).firstResultOptional().map(CatalogMapper::toDomain));
    }

    @Override
    public HsCode save(HsCode hsCode) {
        HsCodeEntity entity = dao.find("code", hsCode.code()).firstResult();
        if (entity == null) entity = new HsCodeEntity();
        CatalogMapper.apply(hsCode, entity);
        if (entity.id == null) dao.persist(entity);
        dao.flush();
        RequestReads.forget(reads);
        return CatalogMapper.toDomain(entity);
    }

    @Override
    public void deleteByCode(String code) {
        dao.delete("code", code);
        RequestReads.forget(reads);
    }
}
