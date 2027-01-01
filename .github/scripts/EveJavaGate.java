// Parse-only structural AST analyzer for EVE Phase 1 Gate 1 (thread safety & duplicate primitives)
// and Gate 2 (file/method/constructor/callback/lambda physical line sizes).
// No Android SDK, project classes, or annotation processors are loaded.
// Target compatibility: JDK 17+.
import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.lang.model.element.Modifier;
import javax.tools.*;

public final class EveJavaGate {
    private static final Set<String> UI_ENTRY_METHODS = Set.of(
        "createView", "onCreateView", "onFragmentCreate", "onFragmentDestroy", "onResume",
        "onPause", "onClick", "onItemClick", "onBindViewHolder", "onCreateViewHolder",
        "onViewCreated", "onMeasure", "onDraw", "onLayout", "onTouchEvent",
        "onViewAttachedToWindow", "onAttachedToWindow", "onDetachedFromWindow",
        "onCreate", "onStart", "onStop", "onDestroy", "onBackPressed",
        "onDialogDismiss", "onSelectionChanged", "onTextChanged", "afterTextChanged",
        "didReceivedNotification"
    );

    private static final Set<String> UI_CALLBACK_REGISTRARS = Set.of(
        "runOnUIThread", "runOnUiThread", "post", "postDelayed",
        "setOnClickListener", "setOnItemClickListener", "setOnLongClickListener",
        "setOnTouchListener", "setOnApplyWindowInsetsListener", "setOnCheckedChangeListener",
        "setOnEditorActionListener", "setOnFocusChangeListener", "setOnDismissListener",
        "setOnCancelListener", "setOnShowListener", "addTextChangedListener",
        "setScrollListener", "addOnScrollListener", "setOnScrollListener",
        "setPositiveButton", "setNegativeButton", "setNeutralButton", "setItems"
    );

    private static final Set<String> WORKER_DISPATCH_METHODS = Set.of(
        "postRunnable", "execute", "submit", "runAsync", "supplyAsync",
        "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay",
        "executeOnExecutor", "start"
    );

    private static final Set<String> IO_CONSTRUCTORS = Set.of(
        "FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
        "RandomAccessFile", "PdfRenderer", "ZipFile", "ZipInputStream", "ZipOutputStream",
        "Socket", "SSLSocket", "ServerSocket", "DatagramSocket"
    );

    private static final Set<String> JSON_PARSE_CONSTRUCTORS = Set.of(
        "JSONObject", "JSONArray", "JSONTokener"
    );

    private static final Set<String> DB_METHODS = Set.of(
        "rawQuery", "execSQL", "getWritableDatabase", "getReadableDatabase",
        "queryFinalized", "executeFast", "compileStatement", "insertOrThrow",
        "replaceOrThrow", "updateWithOnConflict", "deleteDatabase"
    );

    private static final Set<String> SQLITE_TYPED_METHODS = Set.of(
        "beginTransaction", "beginTransactionNonExclusive",
        "beginTransactionWithListener", "beginTransactionWithListenerNonExclusive",
        "setTransactionSuccessful", "endTransaction", "yieldIfContendedSafely",
        "commitTransaction", "query", "insert", "update", "delete", "replace"
    );

    private static final Set<String> FILE_DISK_METHODS = Set.of(
        "listFiles", "list", "exists", "isFile", "isDirectory", "length",
        "lastModified", "createNewFile", "mkdir", "mkdirs", "delete",
        "renameTo", "setLastModified", "canRead", "canWrite",
        "getCanonicalPath", "getCanonicalFile", "getFreeSpace",
        "getTotalSpace", "getUsableSpace"
    );

    private static final Set<String> FILE_RETURNING_METHODS = Set.of(
        "getFilesDir", "getCacheDir", "getExternalFilesDir",
        "getExternalCacheDir", "getParentFile", "getCanonicalFile",
        "getAbsoluteFile"
    );

    private static final Set<String> BLOCKING_METHODS = Set.of(
        "sleep", "await", "join", "acquire", "acquireUninterruptibly"
    );

    private static final Set<String> STORAGE_OP_REGEX_TOKENS = Set.of(
        "load", "save", "upsert", "delete", "getPending", "clear", "query",
        "read", "write", "insert", "update", "find", "fetch", "put", "remove",
        "mark", "record", "persist", "prune", "list", "count", "has", "exists"
    );

    private static final Set<String> BANNED_PRIMITIVE_FQNS = Set.of(
        "android.widget.CheckBox",
        "android.widget.Switch",
        "android.widget.RadioButton",
        "android.widget.Button",
        "android.widget.Spinner",
        "android.widget.SeekBar",
        "android.widget.ProgressBar",
        "android.widget.ListView",
        "android.widget.Toast",
        "android.app.ProgressDialog",
        "android.app.AlertDialog",
        "androidx.appcompat.widget.AppCompatButton",
        "androidx.appcompat.widget.SwitchCompat",
        "androidx.appcompat.app.AlertDialog",
        "androidx.compose.ui.platform.ComposeView",
        "com.google.android.material.button.MaterialButton",
        "com.google.android.material.dialog.MaterialAlertDialogBuilder"
    );

    private static final Map<String, String> BANNED_PRIMITIVE_SIMPLE = Map.ofEntries(
        Map.entry("CheckBox", "android.widget.CheckBox"),
        Map.entry("Switch", "android.widget.Switch"),
        Map.entry("RadioButton", "android.widget.RadioButton"),
        Map.entry("Button", "android.widget.Button"),
        Map.entry("Spinner", "android.widget.Spinner"),
        Map.entry("SeekBar", "android.widget.SeekBar"),
        Map.entry("ProgressBar", "android.widget.ProgressBar"),
        Map.entry("ListView", "android.widget.ListView"),
        Map.entry("Toast", "android.widget.Toast"),
        Map.entry("ProgressDialog", "android.app.ProgressDialog"),
        Map.entry("AppCompatButton", "androidx.appcompat.widget.AppCompatButton"),
        Map.entry("SwitchCompat", "androidx.appcompat.widget.SwitchCompat"),
        Map.entry("ComposeView", "androidx.compose.ui.platform.ComposeView"),
        Map.entry("MaterialButton", "com.google.android.material.button.MaterialButton"),
        Map.entry("MaterialAlertDialogBuilder", "com.google.android.material.dialog.MaterialAlertDialogBuilder")
    );

    private static final Set<String> TELEGRAM_PRIMITIVE_NAMES = Set.of(
        "CheckBox2", "CheckBoxSquare", "Switch", "RadioButton", "ActionBar",
        "AlertDialog", "RecyclerListView", "EditTextBoldCursor", "BottomSheet"
    );

    private static final class MethodInfo {
        final String fileRel;
        final String className;
        final String simpleClassName;
        final String methodName;
        final int arity;
        final String symbolKey;
        final String qualifiedKey;
        final boolean isUiEntry;
        final boolean isPrivate;
        final boolean isStatic;
        final boolean isSynchronized;
        final int startLine;
        final int endLine;
        final int lineCount;
        final MethodTree tree;
        final CompilationUnitTree unit;
        final Set<String> directCalls = new LinkedHashSet<>();
        final Map<String, Integer> directCallLines = new LinkedHashMap<>();
        final Set<String> uiCallbackRefTargets = new LinkedHashSet<>();
        final Map<String, Integer> uiCallbackRefLines = new LinkedHashMap<>();
        final Set<String> uiCallbackDirectCalls = new LinkedHashSet<>();
        final Map<String, Integer> uiCallbackDirectCallLines = new LinkedHashMap<>();
        final List<OpHit> directOps = new ArrayList<>();

        MethodInfo(String fileRel, String className, String simpleClassName, String methodName,
                   int arity, boolean isUiEntry, boolean isPrivate, boolean isStatic,
                   boolean isSynchronized, int startLine, int endLine, MethodTree tree,
                   CompilationUnitTree unit) {
            this.fileRel = fileRel;
            this.className = className;
            this.simpleClassName = simpleClassName;
            this.methodName = methodName;
            this.arity = arity;
            this.symbolKey = className + "#" + methodName + "/" + arity;
            this.qualifiedKey = fileRel + "::" + symbolKey;
            this.isUiEntry = isUiEntry;
            this.isPrivate = isPrivate;
            this.isStatic = isStatic;
            this.isSynchronized = isSynchronized;
            this.startLine = startLine;
            this.endLine = endLine;
            this.lineCount = Math.max(1, endLine - startLine + 1);
            this.tree = tree;
            this.unit = unit;
        }
    }

    private static final class OpHit {
        final int line;
        final String op;
        final String kind;
        final boolean inSynchronized;
        final boolean insideCallbackLambda;

        OpHit(int line, String op, String kind, boolean inSynchronized, boolean insideCallbackLambda) {
            this.line = line;
            this.op = op;
            this.kind = kind;
            this.inSynchronized = inSynchronized;
            this.insideCallbackLambda = insideCallbackLambda;
        }
    }

    private static final class ThreadFinding {
        final String fileRel;
        final int line;
        final int entryCallLine;
        final String entrySymbol;
        final String ownerSymbol;
        final String op;
        final String kind;
        final boolean crossClass;
        final String chain;

        ThreadFinding(String fileRel, int line, int entryCallLine, String entrySymbol,
                      String ownerSymbol, String op, String kind, boolean crossClass, String chain) {
            this.fileRel = fileRel;
            this.line = line;
            this.entryCallLine = entryCallLine;
            this.entrySymbol = entrySymbol;
            this.ownerSymbol = ownerSymbol;
            this.op = op;
            this.kind = kind;
            this.crossClass = crossClass;
            this.chain = chain;
        }
    }

    private static final class PrimitiveFinding {
        final String fileRel;
        final int line;
        final String symbol;
        final String rule;
        final String detail;

        PrimitiveFinding(String fileRel, int line, String symbol, String rule, String detail) {
            this.fileRel = fileRel;
            this.line = line;
            this.symbol = symbol;
            this.rule = rule;
            this.detail = detail;
        }
    }

    private static final class SizeCallable {
        final String fileRel;
        final String symbol;
        final String kind;
        final int startLine;
        final int endLine;
        final int lines;

        SizeCallable(String fileRel, String symbol, String kind, int startLine, int endLine) {
            this.fileRel = fileRel;
            this.symbol = symbol;
            this.kind = kind;
            this.startLine = startLine;
            this.endLine = endLine;
            this.lines = Math.max(1, endLine - startLine + 1);
        }
    }

    private static final class FileMetrics {
        final String fileRel;
        final int utf8Bytes;
        final int physicalLines;
        final List<SizeCallable> callables = new ArrayList<>();

        FileMetrics(String fileRel, int utf8Bytes, int physicalLines) {
            this.fileRel = fileRel;
            this.utf8Bytes = utf8Bytes;
            this.physicalLines = physicalLines;
        }
    }

    private static int countPhysicalLines(byte[] bytes) {
        if (bytes.length == 0) return 0;
        int lines = 1;
        for (byte b : bytes) {
            if (b == '\n') lines++;
        }
        if (bytes[bytes.length - 1] == '\n') lines--;
        return Math.max(1, lines);
    }

    private static int lineOf(CompilationUnitTree unit, SourcePositions positions, Tree node) {
        long start = positions.getStartPosition(unit, node);
        if (start < 0) return 1;
        return (int) unit.getLineMap().getLineNumber(start);
    }

    private static int endLineOf(CompilationUnitTree unit, SourcePositions positions, Tree node) {
        long end = positions.getEndPosition(unit, node);
        if (end < 0) return lineOf(unit, positions, node);
        long pos = end > 0 ? end - 1 : end;
        return Math.max(lineOf(unit, positions, node), (int) unit.getLineMap().getLineNumber(pos));
    }

    private static String simpleTypeName(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        int lt = t.indexOf('<');
        if (lt >= 0) t = t.substring(0, lt);
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1) : t;
    }

    private static boolean isStorageReceiver(String receiver, Map<String, String> fieldTypes,
                                             Map<String, String> localTypes) {
        if (receiver == null || receiver.isEmpty()) return false;
        String r = receiver.trim();
        if (r.startsWith("this.")) r = r.substring(5);
        if (r.contains("EveStorage.getInstance(") || r.equals("EveStorage")) return true;
        if (r.equals("storage") || r.equals("eveStorage") || r.equals("storage()") || r.equals("eveStorage()")) return true;
        if (r.equals("getStorage()") || r.equals("getEveStorage()")) return true;
        String t = localTypes.getOrDefault(r, fieldTypes.getOrDefault(r, ""));
        if (t.endsWith("EveStorage") || t.endsWith("SQLiteDatabase")) return true;
        return false;
    }

    private static boolean isStorageOpName(String op) {
        if (op == null || op.isEmpty()) return false;
        for (String prefix : STORAGE_OP_REGEX_TOKENS) {
            if (op.startsWith(prefix)) {
                if (op.length() == prefix.length() || Character.isUpperCase(op.charAt(prefix.length()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String resolveImportedType(String raw, Map<String, String> imports, String pkg) {
        if (raw == null || raw.isEmpty()) return "";
        String t = raw.trim();
        int lt = t.indexOf('<');
        if (lt >= 0) t = t.substring(0, lt);
        if (t.contains(".")) return t;
        if (imports.containsKey(t)) return imports.get(t);
        if (t.equals("Switch")) {
            // Only flag android.widget.Switch when imported or unqualified without Telegram Switch import
            return "";
        }
        return pkg.isEmpty() ? t : pkg + "." + t;
    }

    private static String resolveRawReceiverType(String rawType, Map<String, String> imports,
                                                 Set<String> wildcardImports, String pkg) {
        if (rawType == null || rawType.isEmpty()) return "";
        String t = rawType.trim();
        int lt = t.indexOf('<');
        if (lt >= 0) t = t.substring(0, lt);
        if (t.contains(".")) return t;
        if (imports.containsKey(t)) return imports.get(t);
        if (t.equals("File") && wildcardImports.contains("java.io")) return "java.io.File";
        if (t.equals("SQLiteDatabase")) {
            if (wildcardImports.contains("android.database.sqlite")) return "android.database.sqlite.SQLiteDatabase";
            if (wildcardImports.contains("org.telegram.SQLite")) return "org.telegram.SQLite.SQLiteDatabase";
        }
        return pkg.isEmpty() ? t : pkg + "." + t;
    }

    private static boolean isKnownFileExpr(ExpressionTree expr, Map<String, String> fieldRawTypes,
                                           Map<String, String> localRawTypes, Map<String, String> imports,
                                           Set<String> wildcardImports, String pkg) {
        if (expr == null) return false;
        while (true) {
            if (expr instanceof ParenthesizedTree pt) {
                expr = pt.getExpression();
            } else if (expr instanceof TypeCastTree tc) {
                String castFqn = resolveRawReceiverType(tc.getType().toString(), imports, wildcardImports, pkg);
                if (castFqn.equals("java.io.File")) return true;
                expr = tc.getExpression();
            } else {
                break;
            }
        }
        if (expr instanceof NewClassTree nct) {
            String fqn = resolveRawReceiverType(nct.getIdentifier().toString(), imports, wildcardImports, pkg);
            return fqn.equals("java.io.File");
        }
        if (expr instanceof MethodInvocationTree mit) {
            ExpressionTree sel = mit.getMethodSelect();
            String mName = sel instanceof MemberSelectTree ms ? ms.getIdentifier().toString() : sel.toString();
            if (FILE_RETURNING_METHODS.contains(mName)) return true;
        }
        String r = expr.toString().trim();
        if (r.startsWith("this.")) r = r.substring(5);
        String rawType = localRawTypes.getOrDefault(r, fieldRawTypes.getOrDefault(r, ""));
        if (rawType.isEmpty()) return false;
        String fqn = resolveRawReceiverType(rawType, imports, wildcardImports, pkg);
        return fqn.equals("java.io.File");
    }

    private static boolean isKnownSqliteDbExpr(ExpressionTree expr, Map<String, String> fieldRawTypes,
                                               Map<String, String> localRawTypes, Map<String, String> imports,
                                               Set<String> wildcardImports, String pkg) {
        if (expr == null) return false;
        while (true) {
            if (expr instanceof ParenthesizedTree pt) {
                expr = pt.getExpression();
            } else if (expr instanceof TypeCastTree tc) {
                String castFqn = resolveRawReceiverType(tc.getType().toString(), imports, wildcardImports, pkg);
                if (castFqn.equals("android.database.sqlite.SQLiteDatabase")
                        || castFqn.equals("org.telegram.SQLite.SQLiteDatabase")) {
                    return true;
                }
                expr = tc.getExpression();
            } else {
                break;
            }
        }
        if (expr instanceof MethodInvocationTree mit) {
            ExpressionTree sel = mit.getMethodSelect();
            String mName = sel instanceof MemberSelectTree ms ? ms.getIdentifier().toString() : sel.toString();
            if (mName.equals("getWritableDatabase") || mName.equals("getReadableDatabase")) return true;
        }
        String r = expr.toString().trim();
        if (r.startsWith("this.")) r = r.substring(5);
        String rawType = localRawTypes.getOrDefault(r, fieldRawTypes.getOrDefault(r, ""));
        if (rawType.isEmpty()) return false;
        String fqn = resolveRawReceiverType(rawType, imports, wildcardImports, pkg);
        return fqn.equals("android.database.sqlite.SQLiteDatabase")
            || fqn.equals("org.telegram.SQLite.SQLiteDatabase");
    }

    private static int[] expectedCallbackArities(String registrarOp) {
        return switch (registrarOp) {
            case "runOnUIThread", "runOnUiThread", "post", "postDelayed" -> new int[]{0};
            case "setOnClickListener", "setOnLongClickListener", "setOnDismissListener",
                 "setOnCancelListener", "setOnShowListener", "afterTextChanged" -> new int[]{1};
            case "setOnTouchListener", "setOnApplyWindowInsetsListener", "setOnCheckedChangeListener",
                 "setOnFocusChangeListener", "setPositiveButton", "setNegativeButton",
                 "setNeutralButton", "setItems" -> new int[]{2};
            case "setOnEditorActionListener" -> new int[]{3};
            case "setOnItemClickListener" -> new int[]{2, 4};
            default -> null;
        };
    }

    private static String classifyBannedPrimitive(String rawType, Map<String, String> imports,
                                                  Set<String> wildcardImports, String pkg) {
        if (rawType == null || rawType.isEmpty()) return null;
        String t = rawType.trim();
        int lt = t.indexOf('<');
        if (lt >= 0) t = t.substring(0, lt);
        if (BANNED_PRIMITIVE_FQNS.contains(t)) return t;
        if (t.contains(".")) return null;
        String imported = imports.get(t);
        if (imported != null) {
            if (BANNED_PRIMITIVE_FQNS.contains(imported)) return imported;
            return null;
        }
        String candidate = BANNED_PRIMITIVE_SIMPLE.get(t);
        if (candidate != null) {
            int dot = candidate.lastIndexOf('.');
            String candPkg = dot > 0 ? candidate.substring(0, dot) : "";
            if (wildcardImports.contains(candPkg)) {
                return candidate;
            }
            // Telegram package has its own Switch / RadioButton / ActionBar / AlertDialog;
            // do not falsely classify org.telegram.ui.Components.Switch as android.widget.Switch.
            if (TELEGRAM_PRIMITIVE_NAMES.contains(t) && (pkg.startsWith("org.telegram.")
                    || wildcardImports.contains("org.telegram.ui.Components")
                    || wildcardImports.contains("org.telegram.ui.ActionBar"))) {
                return null;
            }
        }
        return null;
    }

    private static final class ParsedUnit {
        final String fileRel;
        final String pkg;
        final CompilationUnitTree unit;
        final Map<String, String> imports = new HashMap<>();
        final Set<String> wildcardImports = new HashSet<>();
        final FileMetrics metrics;
        final List<MethodInfo> methods = new ArrayList<>();
        final List<PrimitiveFinding> primitives = new ArrayList<>();

        ParsedUnit(String fileRel, String pkg, CompilationUnitTree unit, FileMetrics metrics) {
            this.fileRel = fileRel;
            this.pkg = pkg;
            this.unit = unit;
            this.metrics = metrics;
        }
    }

    private static void analyzeClassUnit(
            ParsedUnit parsed,
            SourcePositions positions,
            List<MethodInfo> allMethods,
            Map<String, List<MethodInfo>> methodsByClassAndSig,
            Map<String, List<MethodInfo>> methodsBySimpleAndSig
    ) {
        for (ImportTree imp : parsed.unit.getImports()) {
            String q = imp.getQualifiedIdentifier().toString();
            if (q.endsWith(".*")) {
                parsed.wildcardImports.add(q.substring(0, q.length() - 2));
            } else {
                int dot = q.lastIndexOf('.');
                if (dot >= 0) {
                    parsed.imports.put(q.substring(dot + 1), q);
                }
            }
        }

        // Track imports of prohibited primitives directly (even if used via static methods)
        for (ImportTree imp : parsed.unit.getImports()) {
            if (imp.isStatic()) continue;
            String q = imp.getQualifiedIdentifier().toString();
            if (BANNED_PRIMITIVE_FQNS.contains(q)) {
                parsed.primitives.add(new PrimitiveFinding(
                    parsed.fileRel,
                    lineOf(parsed.unit, positions, imp),
                    simpleTypeName(q),
                    "banned_primitive_import",
                    "Prohibited primitive import: " + q
                ));
            }
        }

        new TreeScanner<Void, Void>() {
            private final Deque<String> classStack = new ArrayDeque<>();
            private final Deque<String> simpleStack = new ArrayDeque<>();
            private final Deque<Map<String, String>> fieldTypeStack = new ArrayDeque<>();
            private final Deque<Map<String, String>> fieldRawTypeStack = new ArrayDeque<>();
            private final Deque<Integer> anonCounterStack = new ArrayDeque<>();
            private final Set<ClassTree> uiCallbackAnonClasses = Collections.newSetFromMap(new IdentityHashMap<>());

            private void scanFieldInitializerPrimitives(ExpressionTree init, String ownerSymbol,
                                                        Map<String, String> fields) {
                if (init == null) return;
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitNewClass(NewClassTree nct, Void unused) {
                        String rawIdent = nct.getIdentifier().toString();
                        String banned = classifyBannedPrimitive(
                            rawIdent, parsed.imports, parsed.wildcardImports, parsed.pkg);
                        if (banned != null) {
                            parsed.primitives.add(new PrimitiveFinding(
                                parsed.fileRel,
                                lineOf(parsed.unit, positions, nct),
                                ownerSymbol,
                                "banned_primitive_new",
                                "Instantiates prohibited primitive " + banned
                            ));
                        }
                        return super.visitNewClass(nct, unused);
                    }

                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                        ExpressionTree select = call.getMethodSelect();
                        if (select instanceof MemberSelectTree member) {
                            String receiver = member.getExpression().toString();
                            String op = member.getIdentifier().toString();
                            String bannedRec = classifyBannedPrimitive(
                                receiver, parsed.imports, parsed.wildcardImports, parsed.pkg);
                            if (bannedRec != null) {
                                parsed.primitives.add(new PrimitiveFinding(
                                    parsed.fileRel,
                                    lineOf(parsed.unit, positions, call),
                                    ownerSymbol,
                                    "banned_primitive_call",
                                    "Uses prohibited primitive " + bannedRec + "." + op
                                ));
                            }
                        }
                        return super.visitMethodInvocation(call, unused);
                    }

                    @Override
                    public Void visitClass(ClassTree nested, Void unused) {
                        return null;
                    }
                }.scan(init, null);
                voidUnused(fields);
            }

            private void voidUnused(Object o) {}

            @Override
            public Void visitClass(ClassTree cls, Void unused) {
                boolean isUiCallbackAnon = uiCallbackAnonClasses.contains(cls);
                String simple = cls.getSimpleName().toString();
                if (simple.isEmpty()) {
                    int idx = anonCounterStack.isEmpty() ? 1 : anonCounterStack.peek() + 1;
                    if (!anonCounterStack.isEmpty()) {
                        anonCounterStack.pop();
                        anonCounterStack.push(idx);
                    }
                    simple = "anon$" + idx;
                }
                String fullName = classStack.isEmpty()
                    ? (parsed.pkg.isEmpty() ? simple : parsed.pkg + "." + simple)
                    : classStack.peek() + "$" + simple;
                classStack.push(fullName);
                simpleStack.push(simple);
                anonCounterStack.push(0);

                Map<String, String> fields = fieldTypeStack.isEmpty()
                    ? new HashMap<>()
                    : new HashMap<>(fieldTypeStack.peek());
                Map<String, String> fieldRawTypes = fieldRawTypeStack.isEmpty()
                    ? new HashMap<>()
                    : new HashMap<>(fieldRawTypeStack.peek());
                for (Tree m : cls.getMembers()) {
                    if (m instanceof VariableTree vt) {
                        String rawVt = vt.getType() != null ? vt.getType().toString() : "";
                        fields.put(vt.getName().toString(), simpleTypeName(rawVt));
                        fieldRawTypes.put(vt.getName().toString(), rawVt);
                        // Check field wrapping a banned primitive
                        String bannedField = classifyBannedPrimitive(
                            rawVt, parsed.imports, parsed.wildcardImports, parsed.pkg);
                        if (bannedField != null && !cls.getSimpleName().toString().isEmpty()) {
                            parsed.primitives.add(new PrimitiveFinding(
                                parsed.fileRel,
                                lineOf(parsed.unit, positions, vt),
                                fullName + "." + vt.getName(),
                                "wrapped_banned_primitive",
                                "Field wraps prohibited primitive " + bannedField
                            ));
                        }
                        if (vt.getInitializer() != null) {
                            scanFieldInitializerPrimitives(vt.getInitializer(), fullName + "." + vt.getName(), fields);
                        }
                    }
                }
                fieldTypeStack.push(fields);
                fieldRawTypeStack.push(fieldRawTypes);

                // Check extends clause for banned primitive subclass
                if (cls.getExtendsClause() != null) {
                    String extRaw = cls.getExtendsClause().toString();
                    String bannedExt = classifyBannedPrimitive(
                        extRaw, parsed.imports, parsed.wildcardImports, parsed.pkg);
                    if (bannedExt != null) {
                        parsed.primitives.add(new PrimitiveFinding(
                            parsed.fileRel,
                            lineOf(parsed.unit, positions, cls),
                            fullName,
                            "banned_primitive_subclass",
                            "Class extends prohibited primitive " + bannedExt
                        ));
                    }
                }

                // Scan methods, constructors, static/instance initializers (line-free disambiguated keys)
                Map<String, Integer> seenInitCounts = new HashMap<>();
                Map<String, Integer> seenMethodSigs = new HashMap<>();
                for (Tree member : cls.getMembers()) {
                    if (member instanceof MethodTree mt) {
                        String sig = fullName + "#" + mt.getName().toString() + "/" + mt.getParameters().size();
                        int ord = seenMethodSigs.merge(sig, 1, Integer::sum);
                        String sizeSig = ord == 1 ? sig : (sig + "#" + ord);
                        recordMethod(mt, fullName, simple, fields, fieldRawTypes, isUiCallbackAnon, sizeSig);
                    } else if (member instanceof BlockTree bt) {
                        int s = lineOf(parsed.unit, positions, bt);
                        int e = endLineOf(parsed.unit, positions, bt);
                        String kind = bt.isStatic() ? "static_initializer" : "initializer";
                        int ord = seenInitCounts.merge(kind, 1, Integer::sum);
                        String sym = ord == 1
                            ? fullName + "#<" + kind + ">"
                            : fullName + "#<" + kind + ">#" + ord;
                        parsed.metrics.callables.add(
                            new SizeCallable(parsed.fileRel, sym, kind, s, e));
                    }
                }

                super.visitClass(cls, unused);
                fieldRawTypeStack.pop();
                fieldTypeStack.pop();
                anonCounterStack.pop();
                simpleStack.pop();
                classStack.pop();
                return null;
            }

            private void recordMethod(MethodTree mt, String fullClass, String simpleClass,
                                      Map<String, String> fields, Map<String, String> fieldRawTypes,
                                      boolean isUiCallbackAnon, String sizeSymbol) {
                String name = mt.getName().toString();
                int arity = mt.getParameters().size();
                Set<Modifier> mods = mt.getModifiers().getFlags();
                boolean isPrivate = mods.contains(Modifier.PRIVATE);
                boolean isStatic = mods.contains(Modifier.STATIC);
                boolean isSync = mods.contains(Modifier.SYNCHRONIZED);
                boolean isUiEntry = UI_ENTRY_METHODS.contains(name)
                    || (isUiCallbackAnon && !name.equals("<init>"));
                int startLine = lineOf(parsed.unit, positions, mt);
                int endLine = endLineOf(parsed.unit, positions, mt);

                String kind = name.equals("<init>") ? "constructor" : "method";
                parsed.metrics.callables.add(
                    new SizeCallable(parsed.fileRel, sizeSymbol, kind, startLine, endLine));

                MethodInfo info = new MethodInfo(
                    parsed.fileRel, fullClass, simpleClass, name, arity,
                    isUiEntry, isPrivate, isStatic, isSync, startLine, endLine, mt, parsed.unit
                );
                parsed.methods.add(info);
                allMethods.add(info);
                methodsByClassAndSig.computeIfAbsent(fullClass + "#" + name + "/" + arity, k -> new ArrayList<>()).add(info);
                methodsBySimpleAndSig.computeIfAbsent(simpleClass + "#" + name + "/" + arity, k -> new ArrayList<>()).add(info);

                if (mt.getBody() == null) return;

                Map<String, String> locals = new HashMap<>();
                Map<String, String> localRawTypes = new HashMap<>();
                for (VariableTree param : mt.getParameters()) {
                    String rawPt = param.getType() != null ? param.getType().toString() : "";
                    locals.put(param.getName().toString(), simpleTypeName(rawPt));
                    localRawTypes.put(param.getName().toString(), rawPt);
                }

                scanMethodBody(mt.getBody(), info, sizeSymbol, fields, fieldRawTypes, locals, localRawTypes, isSync);
            }

            private void scanMethodBody(BlockTree body, MethodInfo owner,
                                        String methodSizeSymbol,
                                        Map<String, String> fields,
                                        Map<String, String> fieldRawTypes,
                                        Map<String, String> locals,
                                        Map<String, String> localRawTypes,
                                        boolean initialSync) {
                new TreeScanner<Void, Boolean>() {
                    boolean inSync = initialSync;
                    boolean inLambda = false;
                    boolean inWorkerBody = false;
                    int lambdaOrdinal = 0;

                    private String nextLambdaSymbol() {
                        int ord = ++lambdaOrdinal;
                        String base = methodSizeSymbol.contains("#") && methodSizeSymbol.indexOf('#', methodSizeSymbol.indexOf('#') + 1) >= 0
                            ? methodSizeSymbol
                            : (owner.className + "#" + owner.methodName);
                        return base + ":lambda#" + ord;
                    }

                    @Override
                    public Void visitVariable(VariableTree vt, Boolean active) {
                        if (vt.getType() != null) {
                            String rawVt = vt.getType().toString();
                            locals.put(vt.getName().toString(), simpleTypeName(rawVt));
                            localRawTypes.put(vt.getName().toString(), rawVt);
                        }
                        if (vt.getInitializer() instanceof LambdaExpressionTree let) {
                            // Storing a lambda in a variable does not execute it right now,
                            // but we still measure it and scan its body for nested UI callbacks / banned primitives.
                            int s = lineOf(parsed.unit, positions, let);
                            int e = endLineOf(parsed.unit, positions, let);
                            if (e - s + 1 > 1) {
                                parsed.metrics.callables.add(new SizeCallable(
                                    parsed.fileRel,
                                    nextLambdaSymbol(),
                                    "lambda", s, e));
                            }
                            boolean prevLambda = inLambda;
                            boolean prevWorker = inWorkerBody;
                            inLambda = false;
                            inWorkerBody = true;
                            scan(let.getBody(), false);
                            inLambda = prevLambda;
                            inWorkerBody = prevWorker;
                            return null;
                        }
                        return super.visitVariable(vt, active);
                    }

                    @Override
                    public Void visitSynchronized(SynchronizedTree st, Boolean active) {
                        scan(st.getExpression(), active);
                        boolean prev = inSync;
                        inSync = true;
                        scan(st.getBlock(), active);
                        inSync = prev;
                        return null;
                    }

                    @Override
                    public Void visitClass(ClassTree nested, Boolean active) {
                        // Do not conflate nested class method bodies into enclosing method direct ops
                        return null;
                    }

                    @Override
                    public Void visitLambdaExpression(LambdaExpressionTree let, Boolean active) {
                        int s = lineOf(parsed.unit, positions, let);
                        int e = endLineOf(parsed.unit, positions, let);
                        parsed.metrics.callables.add(new SizeCallable(
                            parsed.fileRel,
                            nextLambdaSymbol(),
                            "lambda", s, e));
                        boolean prevLambda = inLambda;
                        inLambda = active;
                        scan(let.getBody(), active);
                        inLambda = prevLambda;
                        return null;
                    }

                    @Override
                    public Void visitNewClass(NewClassTree nct, Boolean active) {
                        String rawIdent = nct.getIdentifier().toString();
                        String simple = simpleTypeName(rawIdent);
                        int line = lineOf(parsed.unit, positions, nct);

                        // Check banned primitive instantiation (qualified or imported or wildcard)
                        String banned = classifyBannedPrimitive(
                            rawIdent, parsed.imports, parsed.wildcardImports, parsed.pkg);
                        if (banned != null) {
                            parsed.primitives.add(new PrimitiveFinding(
                                parsed.fileRel,
                                line,
                                owner.symbolKey,
                                "banned_primitive_new",
                                "Instantiates prohibited primitive " + banned
                            ));
                        }

                        if (active && !inWorkerBody) {
                            if (IO_CONSTRUCTORS.contains(simple)) {
                                owner.directOps.add(new OpHit(line, simple, "io_disk", inSync, inLambda));
                            } else if (JSON_PARSE_CONSTRUCTORS.contains(simple) && !nct.getArguments().isEmpty()) {
                                owner.directOps.add(new OpHit(line, simple, "json_parse", inSync, inLambda));
                            } else if (simple.equals("HttpURLConnection") || simple.equals("OkHttpClient")) {
                                owner.directOps.add(new OpHit(line, simple, "network", inSync, inLambda));
                            }
                            owner.directCalls.add(simple + "#<init>/" + nct.getArguments().size());
                            String fullCtor = resolveImportedType(rawIdent, parsed.imports, parsed.pkg);
                            if (!fullCtor.isEmpty()) {
                                owner.directCalls.add(fullCtor + "#<init>/" + nct.getArguments().size());
                            }
                        }

                        // Arguments to constructor always execute BEFORE construction (on current thread)!
                        for (ExpressionTree arg : nct.getArguments()) {
                            boolean isCb = arg instanceof LambdaExpressionTree
                                || (arg instanceof NewClassTree a && a.getClassBody() != null);
                            if (simple.equals("Thread") && isCb) {
                                // Thread body runs off-thread; still measure lambda size and scan for nested UI dispatch / banned primitives
                                if (arg instanceof LambdaExpressionTree let) {
                                    boolean prevWorker = inWorkerBody;
                                    inWorkerBody = true;
                                    scan(let, false);
                                    inWorkerBody = prevWorker;
                                }
                            } else {
                                scan(arg, active && !isCb);
                            }
                        }
                        if (nct.getClassBody() != null && !simple.equals("Thread") && !simple.equals("AsyncTask")) {
                            // Wait: measure anonymous callback methods separately via outer visitor;
                            // for UI listener anonymous classes, scan their run/onClick if registered in UI callback.
                        }
                        return null;
                    }

                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree call, Boolean active) {
                        ExpressionTree select = call.getMethodSelect();
                        MemberSelectTree member = select instanceof MemberSelectTree m ? m : null;
                        String op = member == null ? select.toString() : member.getIdentifier().toString();
                        String receiver = member == null ? "" : member.getExpression().toString();
                        int line = lineOf(parsed.unit, positions, call);

                        // Check qualified static primitive usage (e.g., android.widget.Toast.makeText)
                        String bannedRec = classifyBannedPrimitive(
                            receiver, parsed.imports, parsed.wildcardImports, parsed.pkg);
                        if (bannedRec != null) {
                            parsed.primitives.add(new PrimitiveFinding(
                                parsed.fileRel,
                                line,
                                owner.symbolKey,
                                "banned_primitive_call",
                                "Uses prohibited primitive " + bannedRec + "." + op
                            ));
                        }

                        // Record receiver expression & ordinary arguments FIRST (they execute on current thread
                        // even if the call itself dispatches a lambda to a worker thread!).
                        if (member != null) {
                            scan(member.getExpression(), active);
                        }
                        boolean isWorkerDispatch = WORKER_DISPATCH_METHODS.contains(op)
                            && !op.equals("runOnUIThread") && !op.equals("runOnUiThread")
                            && !(receiver.endsWith("AndroidUtilities") && op.startsWith("runOn"));
                        boolean isUiRegistrar = UI_CALLBACK_REGISTRARS.contains(op);

                        for (ExpressionTree arg : call.getArguments()) {
                            boolean isLambda = arg instanceof LambdaExpressionTree;
                            boolean isAnon = arg instanceof NewClassTree a && a.getClassBody() != null;
                            boolean isMethodRef = arg instanceof MemberReferenceTree;
                            if (isLambda) {
                                if (isUiRegistrar) {
                                    // UI callback body executes on UI thread even when registered from background!
                                    boolean prevLambda = inLambda;
                                    boolean prevWorker = inWorkerBody;
                                    inLambda = true;
                                    inWorkerBody = false;
                                    scan(arg, true);
                                    inLambda = prevLambda;
                                    inWorkerBody = prevWorker;
                                } else if (isWorkerDispatch) {
                                    // Worker dispatch body executes off-thread; still scan with active=false
                                    // so nested UI-thread callbacks (e.g. runOnUIThread inside execute) and banned primitives are caught!
                                    boolean prevWorker = inWorkerBody;
                                    inWorkerBody = true;
                                    scan(arg, false);
                                    inWorkerBody = prevWorker;
                                } else {
                                    // Unknown callback registrar: do not assume immediate execution on UI thread;
                                    // still record lambda size and check for banned primitives / nested UI registrars.
                                    scan(arg, false);
                                }
                            } else if (isMethodRef) {
                                MemberReferenceTree mr = (MemberReferenceTree) arg;
                                ExpressionTree qual = mr.getQualifierExpression();
                                // Evaluate qualifier expression pre-dispatch (e.g., getHelper()::run)
                                if (qual != null && !(qual instanceof IdentifierTree)) {
                                    scan(qual, active);
                                }
                                if (isUiRegistrar) {
                                    String refName = mr.getName().toString();
                                    String qualStr = qual == null ? "this" : qual.toString().trim();
                                    int[] arities = expectedCallbackArities(op);
                                    List<String> targetKeys = new ArrayList<>();
                                    if (qualStr.equals("this") || qualStr.equals("super")) {
                                        if (arities != null) {
                                            for (int ar : arities) {
                                                targetKeys.add(owner.className + "#" + refName + "/" + ar);
                                                targetKeys.add(owner.simpleClassName + "#" + refName + "/" + ar);
                                            }
                                        } else {
                                            targetKeys.add(owner.className + "#" + refName + "/*");
                                            targetKeys.add(owner.simpleClassName + "#" + refName + "/*");
                                        }
                                    } else {
                                        String lookupQual = qualStr;
                                        if (lookupQual.startsWith("this.")) lookupQual = lookupQual.substring(5);
                                        else if (lookupQual.startsWith("super.")) lookupQual = lookupQual.substring(6);
                                        String qualSimple = simpleTypeName(lookupQual);
                                        String resolvedType = locals.getOrDefault(lookupQual, fields.getOrDefault(lookupQual, qualSimple));
                                        String importedType = resolveImportedType(resolvedType, parsed.imports, parsed.pkg);
                                        if (arities != null) {
                                            for (int ar : arities) {
                                                targetKeys.add(resolvedType + "#" + refName + "/" + ar);
                                                if (!importedType.isEmpty()) {
                                                    targetKeys.add(importedType + "#" + refName + "/" + ar);
                                                }
                                            }
                                        } else {
                                            targetKeys.add(resolvedType + "#" + refName + "/*");
                                            if (!importedType.isEmpty()) {
                                                targetKeys.add(importedType + "#" + refName + "/*");
                                            }
                                        }
                                    }
                                    for (String tk : targetKeys) {
                                        owner.uiCallbackRefTargets.add(tk);
                                        owner.uiCallbackRefLines.putIfAbsent(tk, line);
                                        if (active && !inWorkerBody) {
                                            owner.directCalls.add(tk);
                                            owner.directCallLines.putIfAbsent(tk, line);
                                        }
                                    }
                                }
                                // Worker dispatch method references (e.g., executor.execute(this::bgWork)) run off-thread.
                            } else if (isAnon) {
                                NewClassTree a = (NewClassTree) arg;
                                if (isUiRegistrar && a.getClassBody() != null) {
                                    // Anonymous class registered on UI thread (e.g. runOnUIThread(new Runnable() { run() {} }))
                                    uiCallbackAnonClasses.add(a.getClassBody());
                                }
                                // Still scan constructor arguments of the anonymous class (evaluated pre-dispatch)
                                for (ExpressionTree cArg : a.getArguments()) {
                                    scan(cArg, active);
                                }
                            } else {
                                // Ordinary argument ALWAYS evaluates before dispatch/call!
                                scan(arg, active);
                            }
                        }

                        if (!active || inWorkerBody) {
                            return null;
                        }

                        // Record direct call edges for intra-class & cross-class propagation
                        int arity = call.getArguments().size();
                        if (member == null || receiver.equals("this") || receiver.equals("super")) {
                            String k1 = owner.className + "#" + op + "/" + arity;
                            String k2 = owner.simpleClassName + "#" + op + "/" + arity;
                            owner.directCalls.add(k1);
                            owner.directCalls.add(k2);
                            owner.directCallLines.putIfAbsent(k1, line);
                            owner.directCallLines.putIfAbsent(k2, line);
                            if (inLambda && !owner.isUiEntry) {
                                owner.uiCallbackDirectCalls.add(k1);
                                owner.uiCallbackDirectCalls.add(k2);
                                owner.uiCallbackDirectCallLines.putIfAbsent(k1, line);
                                owner.uiCallbackDirectCallLines.putIfAbsent(k2, line);
                            }
                        } else {
                            String recLookup = receiver;
                            if (recLookup.startsWith("this.")) recLookup = recLookup.substring(5);
                            else if (recLookup.startsWith("super.")) recLookup = recLookup.substring(6);
                            String recSimple = simpleTypeName(recLookup);
                            String resolvedType = locals.getOrDefault(recLookup, fields.getOrDefault(recLookup, recSimple));
                            if (resolvedType.endsWith(")")) {
                                // e.g. EveStorage.getInstance(currentAccount) -> EveStorage
                                int dot = resolvedType.indexOf('.');
                                resolvedType = dot > 0 ? resolvedType.substring(0, dot) : resolvedType;
                            }
                            if (receiver.contains(".getInstance(")) {
                                int idx = receiver.indexOf(".getInstance(");
                                String clsPrefix = receiver.substring(0, idx);
                                resolvedType = simpleTypeName(clsPrefix);
                            }
                            String k1 = resolvedType + "#" + op + "/" + arity;
                            owner.directCalls.add(k1);
                            owner.directCallLines.putIfAbsent(k1, line);
                            if (inLambda && !owner.isUiEntry) {
                                owner.uiCallbackDirectCalls.add(k1);
                                owner.uiCallbackDirectCallLines.putIfAbsent(k1, line);
                            }
                            String importedType = resolveImportedType(resolvedType, parsed.imports, parsed.pkg);
                            if (!importedType.isEmpty()) {
                                String k2 = importedType + "#" + op + "/" + arity;
                                owner.directCalls.add(k2);
                                owner.directCallLines.putIfAbsent(k2, line);
                                if (inLambda && !owner.isUiEntry) {
                                    owner.uiCallbackDirectCalls.add(k2);
                                    owner.uiCallbackDirectCallLines.putIfAbsent(k2, line);
                                }
                            }
                        }

                        // Classify expensive direct operations
                        if (DB_METHODS.contains(op)) {
                            owner.directOps.add(new OpHit(line, op, "sqlite", inSync, inLambda));
                        } else if (member != null && SQLITE_TYPED_METHODS.contains(op)
                                && isKnownSqliteDbExpr(member.getExpression(), fieldRawTypes, localRawTypes,
                                    parsed.imports, parsed.wildcardImports, parsed.pkg)) {
                            owner.directOps.add(new OpHit(line, op, "sqlite", inSync, inLambda));
                        } else if (member != null && FILE_DISK_METHODS.contains(op)
                                && isKnownFileExpr(member.getExpression(), fieldRawTypes, localRawTypes,
                                    parsed.imports, parsed.wildcardImports, parsed.pkg)) {
                            owner.directOps.add(new OpHit(line, op, "io_disk", inSync, inLambda));
                        } else if (isStorageReceiver(receiver, fields, locals) && isStorageOpName(op)) {
                            owner.directOps.add(new OpHit(line, op, "sqlite_storage", inSync, inLambda));
                        } else if (receiver.endsWith("BitmapFactory") && op.startsWith("decode")) {
                            owner.directOps.add(new OpHit(line, op, "bitmap", inSync, inLambda));
                        } else if (receiver.endsWith("Files") && (op.startsWith("read") || op.startsWith("write")
                                || op.equals("newInputStream") || op.equals("newOutputStream") || op.equals("copy")
                                || op.equals("move") || op.equals("delete") || op.equals("deleteIfExists")
                                || op.equals("exists") || op.equals("notExists") || op.equals("list")
                                || op.equals("walk") || op.equals("find") || op.equals("lines")
                                || op.equals("size") || op.equals("createFile") || op.equals("createDirectory")
                                || op.equals("createDirectories") || op.equals("createTempFile")
                                || op.equals("createTempDirectory") || op.equals("getLastModifiedTime")
                                || op.equals("setLastModifiedTime") || op.equals("isRegularFile")
                                || op.equals("isDirectory") || op.equals("isReadable") || op.equals("isWritable")
                                || op.equals("probeContentType"))) {
                            owner.directOps.add(new OpHit(line, op, "io_disk", inSync, inLambda));
                        } else if (op.equals("openConnection") || op.equals("openStream")
                                || op.equals("openInputStream") || op.equals("openOutputStream")
                                || op.equals("getResponseCode") || op.equals("downloadUrl")) {
                            owner.directOps.add(new OpHit(line, op, "network", inSync, inLambda));
                        } else if (op.equals("digest") && receiver.toLowerCase(Locale.ROOT).contains("digest")) {
                            owner.directOps.add(new OpHit(line, op, "crypto", inSync, inLambda));
                        } else if (op.equals("render") && receiver.toLowerCase(Locale.ROOT).contains("page")) {
                            owner.directOps.add(new OpHit(line, op, "pdf_render", inSync, inLambda));
                        } else if (op.equals("commit") && (receiver.toLowerCase(Locale.ROOT).contains("editor")
                                || receiver.contains(".edit()"))) {
                            owner.directOps.add(new OpHit(line, op, "disk_prefs_commit", inSync, inLambda));
                        } else if (op.equals("getAll") && receiver.toLowerCase(Locale.ROOT).contains("prefs")) {
                            owner.directOps.add(new OpHit(line, op, "disk_prefs_scan", inSync, inLambda));
                        } else if (BLOCKING_METHODS.contains(op) && (
                                receiver.endsWith("Thread") || receiver.toLowerCase(Locale.ROOT).contains("latch")
                                || receiver.toLowerCase(Locale.ROOT).contains("semaphore")
                                || receiver.toLowerCase(Locale.ROOT).contains("lock")
                                || op.equals("sleep") || op.equals("await"))) {
                            owner.directOps.add(new OpHit(line, op, "blocking_wait", inSync, inLambda));
                        } else if (op.equals("get") && (receiver.toLowerCase(Locale.ROOT).contains("future")
                                || locals.getOrDefault(receiver, fields.getOrDefault(receiver, "")).contains("Future"))) {
                            owner.directOps.add(new OpHit(line, op, "blocking_wait", inSync, inLambda));
                        } else if (op.equals("wait") && call.getArguments().size() <= 2) {
                            owner.directOps.add(new OpHit(line, op, "blocking_wait", inSync, inLambda));
                        } else if (inSync && (op.equals("load") || op.equals("getInstance"))
                                && receiver.contains("KeyStore")) {
                            owner.directOps.add(new OpHit(line, op, "keystore_sync", inSync, inLambda));
                        } else if ((op.equals("load") || op.equals("getKey")) && receiver.toLowerCase(Locale.ROOT).contains("keystore")) {
                            owner.directOps.add(new OpHit(line, op, "keystore", inSync, inLambda));
                        }
                        return null;
                    }
                }.scan(body, true);
            }
        }.scan(parsed.unit, null);
    }

    private static List<ThreadFinding> propagateUiThreadFindings(
            List<MethodInfo> allMethods,
            Map<String, List<MethodInfo>> byClass,
            Map<String, List<MethodInfo>> bySimple
    ) {
        List<ThreadFinding> findings = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        // Also index methods by class#name/* and simple#name/* for wildcard method-ref arity fallback
        Map<String, List<MethodInfo>> byClassAnyArity = new HashMap<>();
        Map<String, List<MethodInfo>> bySimpleAnyArity = new HashMap<>();
        for (MethodInfo m : allMethods) {
            byClassAnyArity.computeIfAbsent(m.className + "#" + m.methodName + "/*", k -> new ArrayList<>()).add(m);
            bySimpleAnyArity.computeIfAbsent(m.simpleClassName + "#" + m.methodName + "/*", k -> new ArrayList<>()).add(m);
        }

        // Collect UI-callback method references (including those registered inside worker lambdas!)
        List<MethodInfo> uiCallbackEntries = new ArrayList<>();
        Set<MethodInfo> seenCallbackEntries = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodInfo m : allMethods) {
            if (!m.isUiEntry) {
                for (OpHit hit : m.directOps) {
                    if (hit.insideCallbackLambda) {
                        String key = m.fileRel + "|" + m.symbolKey + "|" + hit.op + "|" + hit.kind;
                        if (seen.add(key)) {
                            findings.add(new ThreadFinding(
                                m.fileRel, hit.line, hit.line, m.symbolKey, m.symbolKey,
                                hit.op, hit.kind, false, m.symbolKey + " (ui-callback)"
                            ));
                        }
                    }
                }
            }
            for (String refKey : m.uiCallbackRefTargets) {
                List<MethodInfo> targets = refKey.endsWith("/*")
                    ? byClassAnyArity.getOrDefault(refKey, bySimpleAnyArity.get(refKey))
                    : byClass.getOrDefault(refKey, bySimple.get(refKey));
                if (targets != null && targets.size() == 1) {
                    MethodInfo t = targets.get(0);
                    if (!t.isUiEntry && seenCallbackEntries.add(t)) {
                        uiCallbackEntries.add(t);
                    }
                }
            }
            for (String cbCallKey : m.uiCallbackDirectCalls) {
                List<MethodInfo> targets = byClass.getOrDefault(cbCallKey, bySimple.get(cbCallKey));
                if (targets != null && targets.size() == 1) {
                    MethodInfo t = targets.get(0);
                    if (!t.isUiEntry && seenCallbackEntries.add(t)) {
                        uiCallbackEntries.add(t);
                    }
                }
            }
        }

        // BFS from every UI entry method (plus methods referenced via UI callback registrars)
        List<MethodInfo> roots = new ArrayList<>();
        for (MethodInfo entry : allMethods) {
            if (entry.isUiEntry) roots.add(entry);
        }
        roots.addAll(uiCallbackEntries);
        for (MethodInfo entry : roots) {
            ArrayDeque<Object[]> queue = new ArrayDeque<>();
            Set<MethodInfo> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            queue.add(new Object[]{entry, entry.symbolKey, 0, entry.startLine});
            visited.add(entry);

            while (!queue.isEmpty()) {
                Object[] item = queue.poll();
                MethodInfo cur = (MethodInfo) item[0];
                String chain = (String) item[1];
                int depth = (Integer) item[2];
                int entryCallLine = (Integer) item[3];

                for (OpHit hit : cur.directOps) {
                    boolean cross = !cur.fileRel.equals(entry.fileRel) || !cur.className.equals(entry.className);
                    String kind = hit.inSynchronized && !hit.kind.startsWith("sync_")
                        ? "sync_" + hit.kind : hit.kind;
                    String dedupeKey = entry.fileRel + "|" + entry.symbolKey + "|" + cur.symbolKey + "|" + hit.op + "|" + kind;
                    if (seen.add(dedupeKey)) {
                        findings.add(new ThreadFinding(
                            entry.fileRel,
                            cross ? entry.startLine : hit.line,
                            cross ? entryCallLine : hit.line,
                            entry.symbolKey,
                            cur.symbolKey,
                            hit.op,
                            kind,
                            cross,
                            chain
                        ));
                    }
                }

                if (depth >= 5) continue;
                for (String callKey : cur.directCalls) {
                    List<MethodInfo> targets = callKey.endsWith("/*")
                        ? byClassAnyArity.getOrDefault(callKey, bySimpleAnyArity.get(callKey))
                        : byClass.get(callKey);
                    if (targets == null && !callKey.endsWith("/*")) targets = bySimple.get(callKey);
                    if (targets == null || targets.size() != 1) continue; // Only follow unambiguous targets
                    MethodInfo target = targets.get(0);
                    if (visited.add(target)) {
                        int nextEntryCallLine = depth == 0
                            ? cur.directCallLines.getOrDefault(callKey, entry.startLine)
                            : entryCallLine;
                        queue.add(new Object[]{target, chain + " -> " + target.symbolKey, depth + 1, nextEntryCallLine});
                    }
                }
            }
        }
        return findings;
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: java EveJavaGate.java <repo-root> <file1.java> [file2.java ...]");
            System.exit(2);
        }
        Path repoRoot = Path.of(args[0]).toAbsolutePath().normalize();
        List<Path> sources = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            Path p = Path.of(args[i]);
            if (!p.isAbsolute()) p = repoRoot.resolve(p);
            if (Files.isRegularFile(p)) sources.add(p.normalize());
        }
        if (sources.isEmpty()) {
            System.out.println("{\"files\":[],\"thread_findings\":[],\"primitive_findings\":[],\"limitations\":[\"no_sources\"]}");
            return;
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            System.err.println("No system JavaCompiler available (JDK required).");
            System.exit(2);
        }

        List<ParsedUnit> parsedUnits = new ArrayList<>();
        List<MethodInfo> allMethods = new ArrayList<>();
        Map<String, List<MethodInfo>> byClass = new HashMap<>();
        Map<String, List<MethodInfo>> bySimple = new HashMap<>();
        List<String> parseErrors = new ArrayList<>();

        try (var fm = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            var task = (JavacTask) compiler.getTask(
                null, fm, diagnostics, List.of("-proc:none"), null,
                fm.getJavaFileObjectsFromPaths(sources)
            );
            var positions = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree unit : task.parse()) {
                Path filePath = Path.of(unit.getSourceFile().toUri()).toAbsolutePath().normalize();
                String rel = repoRoot.relativize(filePath).toString().replace('\\', '/');
                byte[] bytes;
                try {
                    bytes = Files.readAllBytes(filePath);
                } catch (IOException ex) {
                    parseErrors.add(rel + ": " + ex.getMessage());
                    continue;
                }
                String pkg = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
                FileMetrics metrics = new FileMetrics(rel, bytes.length, countPhysicalLines(bytes));
                ParsedUnit parsed = new ParsedUnit(rel, pkg, unit, metrics);
                analyzeClassUnit(parsed, positions, allMethods, byClass, bySimple);
                parsedUnits.add(parsed);
            }
            for (var d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    parseErrors.add(d.toString());
                }
            }
        }

        if (!parseErrors.isEmpty()) {
            System.err.println("Java AST parse errors (" + parseErrors.size() + "):");
            for (String e : parseErrors) System.err.println("  " + e);
            System.exit(1);
        }

        List<ThreadFinding> threadFindings = propagateUiThreadFindings(allMethods, byClass, bySimple);
        List<PrimitiveFinding> primitiveFindings = new ArrayList<>();
        for (ParsedUnit p : parsedUnits) primitiveFindings.addAll(p.primitives);

        // Emit JSON
        StringBuilder out = new StringBuilder(65536);
        out.append("{\"files\":[");
        for (int i = 0; i < parsedUnits.size(); i++) {
            FileMetrics m = parsedUnits.get(i).metrics;
            if (i > 0) out.append(',');
            out.append("{\"path\":\"").append(esc(m.fileRel))
               .append("\",\"utf8_bytes\":").append(m.utf8Bytes)
               .append(",\"physical_lines\":").append(m.physicalLines)
               .append(",\"callables\":[");
            for (int j = 0; j < m.callables.size(); j++) {
                SizeCallable c = m.callables.get(j);
                if (j > 0) out.append(',');
                out.append("{\"symbol\":\"").append(esc(c.symbol))
                   .append("\",\"kind\":\"").append(esc(c.kind))
                   .append("\",\"start_line\":").append(c.startLine)
                   .append(",\"end_line\":").append(c.endLine)
                   .append(",\"lines\":").append(c.lines).append('}');
            }
            out.append("]}");
        }
        out.append("],\"thread_findings\":[");
        for (int i = 0; i < threadFindings.size(); i++) {
            ThreadFinding f = threadFindings.get(i);
            if (i > 0) out.append(',');
            out.append("{\"file\":\"").append(esc(f.fileRel))
               .append("\",\"line\":").append(f.line)
               .append(",\"entry_call_line\":").append(f.entryCallLine)
               .append(",\"entry\":\"").append(esc(f.entrySymbol))
               .append("\",\"owner\":\"").append(esc(f.ownerSymbol))
               .append("\",\"op\":\"").append(esc(f.op))
               .append("\",\"kind\":\"").append(esc(f.kind))
               .append("\",\"cross_class\":").append(f.crossClass)
               .append(",\"chain\":\"").append(esc(f.chain)).append("\"}");
        }
        out.append("],\"primitive_findings\":[");
        for (int i = 0; i < primitiveFindings.size(); i++) {
            PrimitiveFinding f = primitiveFindings.get(i);
            if (i > 0) out.append(',');
            out.append("{\"file\":\"").append(esc(f.fileRel))
               .append("\",\"line\":").append(f.line)
               .append(",\"symbol\":\"").append(esc(f.symbol))
               .append("\",\"rule\":\"").append(esc(f.rule))
               .append("\",\"detail\":\"").append(esc(f.detail)).append("\"}");
        }
        out.append("],\"limitations\":[")
           .append("\"parse_only_no_android_sdk_type_resolution\",")
           .append("\"reflection_and_dynamic_dispatch_not_resolved\",")
           .append("\"ambiguous_overloads_or_same_name_methods_across_classes_not_followed\",")
           .append("\"cross_class_bfs_max_depth_5\",")
           .append("\"third_party_or_unparsed_upstream_callees_opaque\"")
           .append("]}");
        System.out.println(out);
    }
}
