# Vocabulary processor

## Resources supplied by dependencies

`-Aquantum.vocabulary.includeTypes=<comma-separated fully qualified class names>`
adds named dependency models/resources/services to the current application's
source-derived vocabulary. Use this only in the host that owns those APIs. A
missing class fails compilation with `VOCABULARY_INCLUDED_TYPE_MISSING`. It does
not load other applications' vocabulary or grant permissions. Consumers borrow
published domains with `Application.uses` instead.

Run a full clean compile in `write` mode after changing the include list, then
bump the identity pack version/content lock and compile in the default `check`
mode. Incremental compilation can otherwise skip the annotation processor.
