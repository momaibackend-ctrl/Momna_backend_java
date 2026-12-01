-- MOMNA-1361, Product decision 01.12.2026 (MOMNA-1146): the router's «When were you born?» collects only the
-- year, on a wheel, and may be declined. The year lives in the profile (CORE-BE-05) and gives the one age
-- rule: birth_year + 19 <= current year means 18 is certain (the calendar «After sex» toggle, the onboarding
-- questions 18+). The full date (profile.birth_date) is no longer asked; its field and column stay for history.
ALTER TABLE momna.user_profiles ADD COLUMN IF NOT EXISTS birth_year INTEGER;
ALTER TABLE momna.user_profiles DROP CONSTRAINT IF EXISTS user_profiles_birth_year_check;
ALTER TABLE momna.user_profiles ADD CONSTRAINT user_profiles_birth_year_check
    CHECK (birth_year IS NULL OR birth_year >= 1900);

INSERT INTO momna.canonical_field_definitions(field_id, namespace, data_type, domain_owner, sensitivity_class,
    validation_schema, definition_version, schema_version)
VALUES ('profile.birth_year', 'profile', 'NUMBER', 'IDENTITY_PROFILE', 'MEDICAL_PRIVATE',
    '{"minimum": 1900, "integer": true, "maximumCurrentYear": true}'::jsonb, 1, 1)
ON CONFLICT (field_id) DO NOTHING;

INSERT INTO momna.canonical_field_definition_versions(field_id, definition_version, namespace, data_type, domain_owner,
    sensitivity_class, validation_schema, schema_version, registry_policy, deprecated_at, created_at, updated_at)
SELECT field_id, definition_version, namespace, data_type, domain_owner, sensitivity_class, validation_schema,
    schema_version, registry_policy, deprecated_at, created_at, updated_at
FROM momna.canonical_field_definitions
WHERE field_id = 'profile.birth_year'
ON CONFLICT (field_id, definition_version) DO NOTHING;
