package be.enrosed.shipping.application;

import be.enrosed.shipping.domain.Carrier;
import be.enrosed.shipping.domain.CarrierMarkup;

import java.util.List;
import java.util.Optional;

public interface CarrierRepository {
    List<Carrier> findAll();
    Optional<Carrier> findById(long id);
    Optional<Carrier> findByName(String name);
    Carrier save(Carrier carrier);
    Carrier saveMarkup(long id, CarrierMarkup expected, CarrierMarkup markup);
    void delete(long id);
}
