import { definePlugin } from "@halo-dev/ui-shared";
import { markRaw } from "vue";
import RiFolderTransferLine from "~icons/ri/folder-transfer-line";
import "./styles/index.css";

export default definePlugin({
  components: {},
  routes: [
    {
      parentName: "ToolsRoot",
      route: {
        path: "storage-migrator",
        name: "StorageMigrator",
        component: () => import("./views/JobListView.vue"),
        meta: {
          title: "存储策略迁移",
          description: "将附件转存到其他存储策略并按需改写链接引用",
          searchable: true,
          hideFooter: true,
          permissions: ["plugin:storage-migrator:admin"],
          menu: {
            name: "存储策略迁移",
            icon: markRaw(RiFolderTransferLine),
            priority: 10,
          },
        },
      },
    },
    {
      parentName: "ToolsRoot",
      route: {
        path: "storage-migrator/new",
        name: "StorageMigratorNew",
        component: () => import("./views/JobNewWizardView.vue"),
        meta: {
          title: "新建迁移任务",
          description: "选择源策略与附件并完成兼容性与影响面预检",
          permissions: ["plugin:storage-migrator:admin"],
        },
      },
    },
    {
      parentName: "ToolsRoot",
      route: {
        path: "storage-migrator/jobs/:name",
        name: "StorageMigratorJobDetail",
        component: () => import("./views/JobDetailView.vue"),
        meta: {
          title: "迁移任务详情",
          description: "查看存储策略迁移任务详情",
          permissions: ["plugin:storage-migrator:admin"],
        },
      },
    },
  ],
  extensionPoints: {},
});
