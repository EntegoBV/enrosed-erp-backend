package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One remembered fact of the mail app itself, by name (for now: that the starting templates were written once). */
@Entity
@Table(name = "inbox_setting")
public class InboxSettingEntity extends PanacheEntityBase {
    public static final String TEMPLATES_SEEDED = "templates_seeded";

    @Id @Column(name = "name", length = 80) public String name;
    @Column(name = "setting_value", columnDefinition = "text") public String value;
}
