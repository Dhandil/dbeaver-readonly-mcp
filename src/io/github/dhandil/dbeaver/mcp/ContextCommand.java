package io.github.dhandil.dbeaver.mcp;

import java.util.*;
import org.eclipse.jface.action.*;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.actions.CompoundContributionItem;
import org.eclipse.ui.services.IEvaluationService;
import org.jkiss.dbeaver.ui.controls.resultset.IResultSetSelection;
import org.eclipse.core.commands.*;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.ui.handlers.HandlerUtil;
import org.jkiss.dbeaver.model.exec.plan.DBCPlanNode;
import org.jkiss.dbeaver.model.navigator.DBNDatabaseNode;
import org.jkiss.dbeaver.model.struct.*;
import org.jkiss.dbeaver.model.struct.rdb.*;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;
import org.jkiss.dbeaver.ui.editors.sql.SQLEditor;

public final class ContextCommand extends AbstractHandler {
    public static final class Service extends CompoundContributionItem {
        // Cocoa clips tab-separated suffixes. Pad to at least the widest sibling label.
        private String label(String state) {
            var display=org.eclipse.swt.widgets.Display.getCurrent();
            var gc=new org.eclipse.swt.graphics.GC(display);
            try {
                String left="启动 / 停止服务";
                int width=Math.max(gc.textExtent("查看最近一次 MCP 查询结果…").x,
                    gc.textExtent(left+"　　启动失败").x);
                int gap=width-gc.textExtent(left+state).x;
                return left+" ".repeat(Math.max(1,gap/Math.max(1,gc.textExtent(" ").x)))+state;
            } finally {gc.dispose();}
        }
        @Override protected IContributionItem[] getContributionItems() {
            var plugin=McpPlugin.instance();
            String state=plugin==null?"已停止":plugin.menuStatus();
            var action=new Action(label(state)) {
                @Override public void run() {
                    var window=PlatformUI.getWorkbench().getActiveWorkbenchWindow();
                    if(window==null || plugin==null)return;
                    try { plugin.toggle(); }
                    catch(Exception e){MessageDialog.openError(window.getShell(),"只读 MCP","操作失败，请检查连接授权及服务状态。");}
                }
            };
            return new IContributionItem[]{new ActionContributionItem(action)};
        }
    }

    public static final class Popup extends CompoundContributionItem {
        @Override protected IContributionItem[] getContributionItems() {
            var window=PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            if(window==null)return new IContributionItem[0];
            var service=window.getService(IEvaluationService.class);
            var raw=service.getCurrentState().getVariable(org.eclipse.ui.ISources.ACTIVE_MENU_SELECTION_NAME);
            ISelection selection=raw instanceof ISelection current?current:window.getSelectionService().getSelection();
            try {
                var editor=WorkbenchTools.currentEditor();
                if(!supported(selection,editor))return new IContributionItem[0];
                return new IContributionItem[]{new ActionContributionItem(new Action("添加到上下文"){
                    @Override public void run(){ add(selection,editor); }
                })};
            } catch(RuntimeException ignored){return new IContributionItem[0];}
        }
    }

    private static boolean supported(ISelection selection,SQLEditor editor) {
        if(selection instanceof ITextSelection text) {
            if(editor==null || PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage().getActivePart()!=editor)return false;
            McpPlugin.instance().contextSource(editor.getDataSourceContainer());
            if(text.getLength()==0)return editor.extractQueryAtPos(text.getOffset())!=null;
            return text.getLength()<=16000 && !text.getText().isBlank();
        }
        if(selection instanceof IResultSetSelection cells){
            if(editor==null || cells.getController()==null || editor.getResultSetController()!=cells.getController())return false;
            McpPlugin.instance().contextSource(editor.getDataSourceContainer());
            var model=cells.getController().getModel();
            return !model.isDirty() && model.getVisibleAttributeCount()>0 && model.getRowCount()>0;
        }
        if(!(selection instanceof IStructuredSelection list)||list.isEmpty()||list.size()>12)return false;
        for(Object o:list.toList()){
            Object item=o instanceof DBNDatabaseNode n?n.getObject():o;
            if(item instanceof DBCPlanNode && editor!=null)McpPlugin.instance().contextSource(editor.getDataSourceContainer());
            else if(item instanceof Throwable && editor!=null && list.size()==1)McpPlugin.instance().contextSource(editor.getDataSourceContainer());
            else if(item instanceof DBSTable || item instanceof DBSTableIndex || item instanceof DBSEntityAttribute)
                McpPlugin.instance().contextSource(((DBSObject)item).getDataSource().getContainer());
            else return false;
        }
        return true;
    }

    @Override public Object execute(ExecutionEvent event) {
        add(HandlerUtil.getCurrentSelection(event),WorkbenchTools.currentEditor());
        return null;
    }

    private static void add(ISelection selection,SQLEditor editor) {
        var window=PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        if(window==null)return;
        try {
            if(!supported(selection,editor))throw new McpFailure("请在已授权连接中选择支持的对象。");
            List<Attachments.Task> jobs;
            if(selection instanceof ITextSelection text)
                jobs=List.of(text.getLength()==0?Attachments.editor(editor,"statement"):
                    Attachments.text(McpPlugin.instance().contextSource(editor.getDataSourceContainer()),"选中 SQL",Attachments.cleanSql(text.getText())));
            else if(selection instanceof IResultSetSelection cells)
                jobs=List.of(Attachments.editor(editor,cells.isEmpty()?"result":"cells"));
            else if(((IStructuredSelection)selection).getFirstElement() instanceof Throwable)
                jobs=List.of(Attachments.editor(editor,"error"));
            else jobs=objects(((IStructuredSelection)selection).toList(),editor);
            var view=(AssistantView)window.getActivePage().showView(AssistantView.ID);
            view.attach(jobs);
            view.setFocus();
        }catch(Exception ex){
            MessageDialog.openInformation(window.getShell(),"添加到上下文",ex instanceof McpFailure?ex.getMessage():"无法读取当前选区。");
        }
    }

    static List<Attachments.Task> objects(Collection<?> selection, SQLEditor editor) {
        if (selection.size() > 12) throw new McpFailure("一次最多添加 12 项。");
        var tasks = new ArrayList<Attachments.Task>();
        for (Object selected : selection) {
            Object item = selected instanceof DBNDatabaseNode node ? node.getObject() : selected;
            if (item instanceof DBCPlanNode plan && editor != null && editor.getDataSourceContainer() != null) {
                var db = McpPlugin.instance().contextSource(editor.getDataSourceContainer());
                var tree = new StringBuilder();
                planTree(plan, tree, 0);
                tasks.add(Attachments.text(db,"执行计划节点",tree.toString()));
                continue;
            }
            if (!(item instanceof DBSObject obj) || obj.getDataSource() == null)
                throw new McpFailure("仅支持已授权的表、视图、字段、索引及 SQL 编辑器执行计划节点。");
            var db = McpPlugin.instance().contextSource(obj.getDataSource().getContainer());
            if (obj instanceof DBSTableIndex index) {
                String title = Attachments.name(index.getTable().getName())+"."+Attachments.name(index.getName());
                tasks.add(new Attachments.Task(db, () -> {
                    var cols = new ArrayList<String>();
                    for (var ref : index.getAttributeReferences(new VoidProgressMonitor()))
                        cols.add(Attachments.name(ref.getTableColumn().getName()));
                    return new Attachments.Entry(db,"索引 "+title,"唯一="+index.isUnique()+" 字段="+cols,null);
                }));
            } else if (obj instanceof DBSEntityAttribute col) {
                String title = Attachments.name(col.getParentObject().getName())+"."+Attachments.name(col.getName());
                tasks.add(Attachments.text(db,"字段 "+title, Attachments.name(col.getTypeName())
                    +" 长度="+col.getMaxLength()+" 非空="+col.isRequired()));
            } else if (obj instanceof DBSTable table) {
                tasks.add(Attachments.table(db,Attachments.name(table.getParentObject().getName()),
                    Attachments.name(table.getName()),table.isView()?"视图":"表"));
            } else throw new McpFailure("请选择表、视图、字段或索引。");
        }
        return tasks;
    }

    private static void planTree(DBCPlanNode plan, StringBuilder out, int depth) {
        if (depth > 12 || out.length() > 4000) return;
        out.append("  ".repeat(depth)).append(plan.getNodeKind()).append('\n');
        var children = plan.getNested();
        if (children != null) for (var child : children) planTree(child,out,depth+1);
    }
}
