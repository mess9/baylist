package org.baylist.util.convert;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.SerializationContext;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

public class OffsetDateTimeSerializer extends ValueSerializer<OffsetDateTime> {

	@Override
	public void serialize(OffsetDateTime offsetDateTime, JsonGenerator gen, SerializationContext provider) {
		gen.writeString(offsetDateTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
	}
}
