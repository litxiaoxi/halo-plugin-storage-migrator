import { defineComponent } from "vue";
import { createMemoryHistory, createRouter, type Router } from "vue-router";

const RouteStub = defineComponent({
  name: "RouteStub",
  setup() {
    return () => null;
  },
});

export function createTestRouter(): Router {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      {
        path: "/tools/storage-migrator",
        name: "StorageMigrator",
        component: RouteStub,
      },
      {
        path: "/tools/storage-migrator/new",
        name: "StorageMigratorNew",
        component: RouteStub,
      },
      {
        path: "/tools/storage-migrator/jobs/:name",
        name: "StorageMigratorJobDetail",
        component: RouteStub,
      },
      {
        path: "/attachments",
        name: "Attachments",
        component: RouteStub,
      },
    ],
  });
}

export async function startRouter(path = "/tools/storage-migrator"): Promise<Router> {
  const router = createTestRouter();
  await router.push(path);
  await router.isReady();
  return router;
}
