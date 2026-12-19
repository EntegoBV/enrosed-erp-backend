package be.enrosed.shipping.adapter.out.persistence;

import be.enrosed.shipping.domain.CarrierMarkup;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** The current tariff and a document's independent copy use the same representation. */
@Converter
public class CarrierMarkupConverter implements AttributeConverter<CarrierMarkup, String> {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String convertToDatabaseColumn(CarrierMarkup value) {
        if (value == null || value.equals(CarrierMarkup.NONE)) return null;
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Transportmarge kon niet worden opgeslagen", e);
        }
    }

    @Override
    public CarrierMarkup convertToEntityAttribute(String json) {
        if (json == null) return CarrierMarkup.NONE;
        try {
            CarrierMarkup schedule = JSON.readValue(json, CarrierMarkup.class);
            return CarrierMarkup.checked(schedule.enabled(), schedule.bands());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Transportmarge kon niet worden gelezen", e);
        }
    }
}
