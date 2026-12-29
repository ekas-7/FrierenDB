-- Hidden variant 1: new rows that separate a correct query from one that only fits the sample data.
INSERT INTO students VALUES
  (31, 'Uma Frost', 'Physics', 3.87),
  (32, 'Vik Shah', 'CS', 2.2),
  (33, 'Wes Moon', NULL, 2.6),
  (34, 'Xia Lund', 'Art', 3.98);
INSERT INTO courses VALUES
  (501, 'Topology', 'Math', 3),
  (502, 'Intro to Genetics', 'Biology', 3),
  (503, 'Math for Artists', 'Art', 2);
INSERT INTO enrollments VALUES
  (31, 502, 'Fall 2024', 2.0),
  (32, 101, 'Fall 2024', 1.5),
  (33, 502, 'Summer 2025', 3.1);
