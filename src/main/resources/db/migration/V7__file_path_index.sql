-- The orphan file sweep asks which stored names a file row still points at, a batch of names at a time.
CREATE INDEX files_path ON files(path);
