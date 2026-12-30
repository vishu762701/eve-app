// Parse only. No Android SDK, project classes or annotation processors are loaded.
import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.tools.*;

public final class UiThreadCheck extends TreeScanner<Void, Boolean> {
    private static final Set<String> UI_METHODS = Set.of(
        "createView", "onCreateView", "onFragmentCreate", "onFragmentDestroy", "onResume",
        "onPause", "onClick", "onItemClick", "onBindViewHolder", "onCreateViewHolder", "onViewCreated",
        "onMeasure", "onDraw", "onLayout", "onTouchEvent", "onViewAttachedToWindow");
    private static final Set<String> UI_CALLBACKS = Set.of(
        "runOnUIThread", "runOnUiThread", "setOnClickListener", "setOnItemClickListener",
        "setOnLongClickListener", "setOnTouchListener", "setOnApplyWindowInsetsListener");
    private static final Set<String> IO_TYPES = Set.of(
        "FileInputStream", "FileOutputStream", "FileReader", "FileWriter", "RandomAccessFile",
        "PdfRenderer", "ZipFile", "Socket");
    private static final Set<String> DB_METHODS = Set.of(
        "rawQuery", "execSQL", "getWritableDatabase", "getReadableDatabase", "queryFinalized",
        "executeFast", "compileStatement");
    private final CompilationUnitTree unit;
    private final SourcePositions positions;
    private Map<String, MethodTree> helpers = Map.of();
    private final Set<MethodTree> checked = new HashSet<>();

    UiThreadCheck(CompilationUnitTree unit, SourcePositions positions) {
        this.unit = unit;
        this.positions = positions;
    }

    private void flag(Tree node, String operation) {
        long line = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, node));
        System.out.println(unit.getSourceFile().getName() + ":" + line +
            ": move " + operation + " off the UI thread");
    }

    @Override public Void visitClass(ClassTree type, Boolean ui) {
        // Without Android type resolution, follow only unambiguous same-class private calls.
        var enclosing = helpers;
        helpers = new HashMap<>();
        for (Tree item : type.getMembers()) {
            if (item instanceof MethodTree m) {
                String key = m.getName() + "/" + m.getParameters().size();
                helpers.put(key, helpers.containsKey(key) ? null : m);
            }
        }
        super.visitClass(type, ui);
        helpers = enclosing;
        return null;
    }

    @Override public Void visitVariable(VariableTree var, Boolean ui) {
        return scan(var.getInitializer(), ui && !(var.getInitializer() instanceof LambdaExpressionTree));
    }

    @Override public Void visitMethod(MethodTree method, Boolean outer) {
        String name = method.getName().toString();
        boolean ui = UI_METHODS.contains(name) || ("run".equals(name) && outer);
        return scan(method.getBody(), ui);
    }

    @Override public Void visitNewClass(NewClassTree node, Boolean ui) {
        String name = node.getIdentifier().toString();
        name = name.substring(name.lastIndexOf('.') + 1);
        if (ui && (IO_TYPES.contains(name) ||
            (Set.of("JSONObject", "JSONArray", "JSONTokener").contains(name) && !node.getArguments().isEmpty()))) {
            flag(node, name);
        }
        for (ExpressionTree arg : node.getArguments()) scan(arg, ui && !(arg instanceof LambdaExpressionTree));
        scan(node.getClassBody(), ui && !"Thread".equals(name));
        return null;
    }

    @Override public Void visitMethodInvocation(MethodInvocationTree call, Boolean ui) {
        ExpressionTree select = call.getMethodSelect();
        MemberSelectTree member = select instanceof MemberSelectTree m ? m : null;
        String op = member == null ? select.toString() : member.getIdentifier().toString();
        String receiver = member == null ? "" : member.getExpression().toString();
        if (ui && (member == null || receiver.equals("this"))) {
            var callee = helpers.get(op + "/" + call.getArguments().size());
            if (callee != null && callee.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.PRIVATE)
                    && checked.add(callee)) scan(callee.getBody(), true);
        }
        if (ui && (DB_METHODS.contains(op)
            || (receiver.endsWith("BitmapFactory") && op.startsWith("decode"))
            || (receiver.endsWith("Files") && op.startsWith("read"))
            || (receiver.contains("EveStorage.getInstance(") || receiver.matches("(this\\.)?(storage|eveStorage)(\\(\\))?"))
                && op.matches("(load|save|upsert|delete|getPending|clear).*")
            || op.matches("openConnection|openStream|openInputStream|openOutputStream|getResponseCode|downloadUrl")
            || (op.equals("digest") && receiver.toLowerCase(Locale.ROOT).contains("digest"))
            || (op.equals("render") && receiver.toLowerCase(Locale.ROOT).contains("page")))) {
            flag(call, op);
        }
        scan(select, ui);
        for (ExpressionTree arg : call.getArguments()) {
            // Registering a callback does not execute its body. Ordinary arguments still run here.
            boolean callback = arg instanceof LambdaExpressionTree
                || (arg instanceof NewClassTree ctor && ctor.getClassBody() != null);
            scan(arg, callback ? UI_CALLBACKS.contains(op) : ui);
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8);
             var paths = Files.walk(Path.of(args[0]))) {
            var sources = paths.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            if (sources.isEmpty()) return;
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"),
                null, files.getJavaFileObjectsFromPaths(sources));
            var positions = Trees.instance(task).getSourcePositions();
            for (var unit : task.parse()) new UiThreadCheck(unit, positions).scan(unit, false);
            for (var diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    throw new IllegalArgumentException(diagnostic.toString());
            }
        }
    }
}
