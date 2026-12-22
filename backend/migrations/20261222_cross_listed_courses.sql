-- MySQL 8. Run once with the app stopped and a verified backup.
-- UW docId starts with term-session-subject-catalog-. Reject unexpected layouts
-- before changing the unique key (ALTER TABLE commits independently).
CREATE TEMPORARY TABLE section_owners (
    section_uuid BINARY(16) PRIMARY KEY,
    old_course BINARY(16) NOT NULL,
    subject_code VARCHAR(255) NOT NULL,
    valid_id BOOLEAN NOT NULL CHECK (valid_id = TRUE)
);

INSERT INTO section_owners
SELECT s.section_uuid, c.course_uuid,
       SUBSTRING_INDEX(SUBSTRING_INDEX(s.doc_id, '-', 3), '-', -1),
       s.doc_id REGEXP '^[0-9]{4}-[[:alnum:]]+-[0-9]{3}-[^-]+-.+'
       AND SUBSTRING_INDEX(s.doc_id, '-', 1) = c.term_code
       AND SUBSTRING_INDEX(SUBSTRING_INDEX(s.doc_id, '-', 4), '-', -1) = c.catalog_number
FROM course_sections s JOIN courses c USING (course_uuid);

ALTER TABLE courses
    DROP INDEX uk_course_term_course_id,
    ADD CONSTRAINT uk_course_term_subject_course_id UNIQUE (term_code, subject_code, course_id);

START TRANSACTION;
INSERT INTO courses (course_uuid, term_code, subject_code, course_id, catalog_number,
                     subject_short_name, unchanged_poll_count)
SELECT UUID_TO_BIN(UUID()), c.term_code, o.subject_code, c.course_id, c.catalog_number,
       COALESCE(names.short_name, CASE WHEN o.subject_code = '520' THEN 'LAND ARC' END), 0
FROM (SELECT DISTINCT old_course, subject_code FROM section_owners) o
JOIN courses c ON c.course_uuid = o.old_course
LEFT JOIN (SELECT subject_code, MAX(subject_short_name) short_name FROM courses GROUP BY subject_code) names
    ON names.subject_code = o.subject_code
WHERE c.subject_code <> o.subject_code;

UPDATE course_sections s
JOIN section_owners o ON o.section_uuid = s.section_uuid
JOIN courses c ON c.course_uuid = o.old_course
JOIN courses target ON target.term_code = c.term_code AND target.course_id = c.course_id
    AND target.subject_code = o.subject_code
SET s.course_uuid = target.course_uuid
WHERE c.subject_code <> o.subject_code;

SELECT ROW_COUNT() AS reassigned_sections;
COMMIT;
DROP TEMPORARY TABLE section_owners;
