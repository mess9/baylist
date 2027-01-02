package org.baylist.util.convert;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.CollectionType;
import tools.jackson.dataformat.yaml.YAMLMapper;
import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY;

@UtilityClass
@Slf4j
@SuppressWarnings("unused")
public class ToJson {

    // мапперы потокобезопасны и дорогие в создании, поэтому по одному на приложение.
    // дефолты Jackson 2: в Jackson 3 null в примитивном поле ответа Todoist стал бы ошибкой
    private static final JsonMapper JSON = mapperSetting(JsonMapper.builderWithJackson2Defaults()).build();
    private static final YAMLMapper YAML = mapperSetting(YAMLMapper.builder().configureForJackson2()).build();

    public static String toJson(Object object) {
        String json = "";

        try {
            ObjectMapper mapper = getObjectMapper();

            json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(object);
        } catch (JacksonException e) {
            log.info("Failed to convert to JSON\n", e);
        }

        return json;
    }

    @NotNull
    public static JsonMapper getObjectMapper() {
        return JSON;
    }

    public static <T> T fromYaml(String string, Class<T> valueType) {
        T t = null;
        if (string == null || string.isEmpty()) {
            throw new IllegalArgumentException("YAML cannot be null or empty");
        }
        try {
            t = YAML.readValue(string, valueType);
        } catch (JacksonException e) {
            log.info("Failed to convert from YAML\n{}", string, e);
        }
        return t;
    }

    public static <T> T fromJson(String string, Class<T> valueType) {
        T t = null;
        if (string == null || string.isEmpty()) {
            throw new IllegalArgumentException("JSON cannot be null or empty");
        }
        try {
            ObjectMapper mapper = getObjectMapper();

            t = mapper.readValue(string, valueType);
        } catch (JacksonException e) {
            log.info("Failed to convert from JSON\n{}", string, e);
        }
        return t;
    }

    public static <T> List<T> fromJsonList(String string, Class<T> valueType) {
        List<T> list = null;
        if (string == null || string.isEmpty()) {
            throw new IllegalArgumentException("JSON array cannot be null or empty");
        }
        try {
            ObjectMapper mapper = getObjectMapper();

            CollectionType listType = mapper.getTypeFactory().constructCollectionType(List.class, valueType);
            list = mapper.readValue(string, listType);
        } catch (JacksonException e) {
            String failMessage = "Failed to convert from JSON\n" + string;
            log.info(failMessage, e);
        }
        return list;
    }

	public static <T> List<T> fromJsonList(String string) {
		List<T> list = null;
		if (string == null || string.isEmpty()) {
			throw new IllegalArgumentException("JSON array cannot be null or empty");
		}
		try {
			ObjectMapper mapper = getObjectMapper();

			list = mapper.readValue(string, new TypeReference<>() {
			});
		} catch (JacksonException e) {
			String failMessage = "Failed to convert from JSON\n" + string;
			log.info(failMessage, e);
		}
		return list;
	}


    private static <B extends MapperBuilder<?, B>> B mapperSetting(B builder) {
        SimpleModule dateTimeModule = new SimpleModule()
                .addDeserializer(LocalDateTime.class, new LocalDateTimeDeserializer())
                .addSerializer(LocalDateTime.class, new LocalDateTimeSerializer())
                .addDeserializer(OffsetDateTime.class, new OffsetDateTimeDeserializer())
                .addSerializer(OffsetDateTime.class, new OffsetDateTimeSerializer());

        return builder
                // новое поле в чужом ответе не должно ломать весь ответ
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(NON_EMPTY))
                .addModule(dateTimeModule);
    }

}
