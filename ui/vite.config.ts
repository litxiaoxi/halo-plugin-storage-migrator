import { fileURLToPath, URL } from "node:url";

import { viteConfig } from "@halo-dev/ui-plugin-bundler-kit/vite";
import tailwindcss from "@tailwindcss/vite";
import Icons from "unplugin-icons/vite";

export default viteConfig({
  vite: {
    plugins: [tailwindcss(), Icons({ compiler: "vue3" })],
    resolve: {
      alias: {
        "@": fileURLToPath(new URL("./src", import.meta.url)),
      },
    },
  },
});
