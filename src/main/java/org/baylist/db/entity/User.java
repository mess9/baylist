package org.baylist.db.entity;


import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.With;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.OffsetDateTime;

@With
@Table("users")
public record User(
		@Id @Column("user_id") Long userId,
		@Column("first_name") String firstName,
		@Column("last_name") String lastName,
		@JsonIgnore @Column("todoist_token") String todoistToken, // секрет, никогда не отдавать наружу
		@Column("registered") OffsetDateTime registered,
		@Column("last_seen") OffsetDateTime lastSeen,
		@Column("suggest_categories") boolean suggestCategories // согласие отправлять слова нейронке
) {

	public String bearerToken() {
		return todoistToken == null ? null : "Bearer " + todoistToken;
	}
}
