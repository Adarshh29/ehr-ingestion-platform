package io.github.adarsh.ehr.normalization.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.adarsh.ehr.common.contract.NormalizedPatient;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Deliberately bounded demonstration parser; not a complete FHIR or HL7 implementation. */
@Component
public class PatientNormalizer {
    private static final int MAX_BYTES = 131_072;
    private static final int MAX_RECORDS = 100;
    private static final Set<String> GENDERS = Set.of("male", "female", "other", "unknown");
    private static final Set<String> ADT_EVENTS = Set.of("A01", "A04", "A08");
    private final ObjectMapper mapper;

    public PatientNormalizer(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<NormalizedPatient> normalize(String format, String payload) {
        if (payload == null || payload.isBlank() || payload.length() > MAX_BYTES
                || payload.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw invalid("INVALID_PAYLOAD", "Payload must contain at most 131072 UTF-8 bytes.");
        }
        if (format == null) {
            throw invalid("UNSUPPORTED_FORMAT", "Supported formats are FHIR_JSON and HL7_V2.");
        }
        return switch (format) {
            case "FHIR_JSON" -> normalizeFhir(payload);
            case "HL7_V2" -> normalizeHl7(payload);
            default -> throw invalid("UNSUPPORTED_FORMAT", "Supported formats are FHIR_JSON and HL7_V2.");
        };
    }

    private List<NormalizedPatient> normalizeFhir(String payload) {
        JsonNode root;
        try {
            root = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(payload);
        } catch (JsonProcessingException ex) {
            throw invalid("INVALID_JSON", "FHIR payload must be one valid JSON object.");
        }
        if (root == null || !root.isObject()) {
            throw invalid("INVALID_FHIR", "FHIR payload must be a Patient or a collection Bundle.");
        }
        String resourceType = requiredText(root, "resourceType", 32);
        if ("Patient".equals(resourceType)) {
            return List.of(patient(root));
        }
        if (!"Bundle".equals(resourceType) || !"collection".equals(optionalText(root, "type", 32))) {
            throw invalid("UNSUPPORTED_FHIR_RESOURCE", "Only Patient and collection Bundle resources are supported.");
        }
        JsonNode entries = root.get("entry");
        if (entries == null || !entries.isArray() || entries.isEmpty() || entries.size() > MAX_RECORDS) {
            throw invalid("INVALID_BUNDLE", "A collection Bundle must contain between 1 and 100 Patient entries.");
        }
        List<NormalizedPatient> patients = new ArrayList<>(entries.size());
        Set<String> ids = new HashSet<>();
        for (JsonNode entry : entries) {
            JsonNode resource = entry.get("resource");
            if (resource == null || !resource.isObject() || !"Patient".equals(optionalText(resource, "resourceType", 32))) {
                throw invalid("INVALID_BUNDLE", "Every Bundle entry must contain an inline Patient resource.");
            }
            NormalizedPatient normalized = patient(resource);
            if (!ids.add(normalized.sourceId())) {
                throw invalid("DUPLICATE_PATIENT", "Patient source IDs must be unique within a Bundle.");
            }
            patients.add(normalized);
        }
        return List.copyOf(patients);
    }

    private NormalizedPatient patient(JsonNode patient) {
        String id = requiredText(patient, "id", 64);
        if (!id.matches("[A-Za-z0-9.-]{1,64}")) {
            throw invalid("INVALID_PATIENT", "Patient ID must follow the supported FHIR ID syntax.");
        }
        JsonNode names = patient.get("name");
        if (names == null || !names.isArray() || names.isEmpty() || !names.get(0).isObject()) {
            throw invalid("INVALID_PATIENT", "Patient must include a first name entry with a family name.");
        }
        String family = requiredText(names.get(0), "family", 100);
        String given = "";
        JsonNode givenNames = names.get(0).get("given");
        if (givenNames != null && !givenNames.isNull()) {
            if (!givenNames.isArray()) {
                throw invalid("INVALID_PATIENT", "Patient given names must be an array.");
            }
            if (!givenNames.isEmpty()) {
                given = checkedText(givenNames.get(0), 100);
            }
        }
        String birthDate = optionalText(patient, "birthDate", 10);
        if (birthDate != null) {
            birthDate = isoDate(birthDate);
        }
        String gender = optionalText(patient, "gender", 16);
        if (gender == null) {
            gender = "unknown";
        }
        if (!GENDERS.contains(gender)) {
            throw invalid("INVALID_PATIENT", "Patient gender must be male, female, other or unknown.");
        }
        return new NormalizedPatient(id, given, family, birthDate, gender);
    }

    private List<NormalizedPatient> normalizeHl7(String payload) {
        String[] segments = payload.strip().split("\\r\\n|\\r|\\n");
        if (segments.length == 0 || !segments[0].startsWith("MSH|^~\\&|")) {
            throw invalid("UNSUPPORTED_HL7", "HL7 requires standard MSH field and encoding delimiters.");
        }
        String[] msh = segments[0].split("\\|", -1);
        if (msh.length < 12 || !msh[11].matches("2\\.[3-8](\\.[0-9])?")) {
            throw invalid("UNSUPPORTED_HL7", "Supported HL7 versions are 2.3 through 2.8.");
        }
        String[] type = msh[8].split("\\^", -1);
        if (type.length < 2 || type.length > 3 || !"ADT".equals(type[0]) || !ADT_EVENTS.contains(type[1])) {
            throw invalid("UNSUPPORTED_HL7", "Supported message types are ADT A01, A04 and A08.");
        }
        String[] pid = null;
        for (int i = 1; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.startsWith("MSH|")) {
                throw invalid("INVALID_HL7", "Exactly one HL7 message is accepted per job.");
            }
            if (segment.startsWith("PID|")) {
                if (pid != null) {
                    throw invalid("INVALID_HL7", "Exactly one PID segment is required.");
                }
                pid = segment.split("\\|", -1);
            }
        }
        if (pid == null || pid.length < 9) {
            throw invalid("INVALID_HL7", "An ADT message must include a PID segment with identity fields.");
        }
        if (pid[3].contains("~") || pid[5].contains("~")) {
            throw invalid("UNSUPPORTED_HL7", "Repeated PID identifiers and names are outside the supported subset.");
        }
        String source = hl7Text(pid[3].split("\\^", -1)[0], 64, true);
        String[] name = pid[5].split("\\^", -1);
        String family = hl7Text(name[0], 100, true);
        String given = name.length > 1 ? hl7Text(name[1], 100, false) : "";
        String birthDate = null;
        if (!pid[7].isBlank()) {
            if (!pid[7].matches("[0-9]{8}")) {
                throw invalid("INVALID_HL7", "PID birth date must use YYYYMMDD without a time component.");
            }
            try {
                birthDate = LocalDate.parse(pid[7], DateTimeFormatter.BASIC_ISO_DATE).toString();
            } catch (DateTimeParseException ex) {
                throw invalid("INVALID_HL7", "PID birth date must be a valid calendar date.");
            }
        }
        String gender = switch (pid[8]) {
            case "M" -> "male";
            case "F" -> "female";
            case "O" -> "other";
            case "U", "" -> "unknown";
            default -> throw invalid("INVALID_HL7", "PID sex must be M, F, O or U.");
        };
        return List.of(new NormalizedPatient(source, given, family, birthDate, gender));
    }

    private String hl7Text(String value, int maxLength, boolean required) {
        if ((required && value.isBlank()) || value.length() > maxLength || value.chars().anyMatch(Character::isISOControl)
                || value.contains("\\") || value.contains("&") || value.contains("~")) {
            throw invalid("INVALID_HL7", "PID identity fields are missing or outside the supported simple-text subset.");
        }
        return value;
    }

    private String isoDate(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw invalid("INVALID_PATIENT", "Patient birth date must use YYYY-MM-DD.");
        }
        try {
            return LocalDate.parse(value).toString();
        } catch (DateTimeParseException ex) {
            throw invalid("INVALID_PATIENT", "Patient birth date must be a valid calendar date.");
        }
    }

    private String requiredText(JsonNode node, String field, int maxLength) {
        String value = optionalText(node, field, maxLength);
        if (value == null || value.isBlank()) {
            throw invalid("INVALID_PATIENT", "A required resource identity or name field is missing.");
        }
        return value;
    }

    private String optionalText(JsonNode node, String field, int maxLength) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : checkedText(value, maxLength);
    }

    private String checkedText(JsonNode value, int maxLength) {
        if (!value.isTextual() || value.textValue().length() > maxLength
                || value.textValue().chars().anyMatch(Character::isISOControl)) {
            throw invalid("INVALID_PATIENT", "Resource fields must contain bounded text without control characters.");
        }
        return value.textValue();
    }

    private InvalidPayloadException invalid(String code, String message) {
        return new InvalidPayloadException(code, message);
    }
}
