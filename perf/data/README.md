# Performance data files

`body.json` is the POST request template used by k6. `ids.txt` and `ids-ci.txt` are generated from the local database after running the corresponding seed SQL; they are not checked in because their contents depend on the database state.

The generated account numbers are syntactically valid S3 internal account numbers. The neighbour stub returns fixed S1 identities and is for isolated performance testing only.
