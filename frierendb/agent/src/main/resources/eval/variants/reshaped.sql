-- Hidden variant 2: rows removed and values changed, so every reference answer moves.
DELETE FROM students WHERE sid = 3 OR sid = 14;
DELETE FROM enrollments WHERE sid = 3 OR sid = 14 OR sid = 5;
UPDATE students SET gpa = NULL WHERE sid = 16;
UPDATE students SET gpa = 3.92 WHERE sid = 7;
UPDATE courses SET dept = 'Math' WHERE cid = 102;
INSERT INTO enrollments VALUES
  (4, 401, 'Fall 2025', NULL), (5, 401, 'Fall 2025', NULL), (6, 401, 'Fall 2025', 1.0),
  (7, 401, 'Spring 2026', NULL), (8, 401, 'Spring 2026', 1.0), (12, 401, 'Fall 2025', NULL),
  (13, 401, 'Fall 2025', 1.0);
