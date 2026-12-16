// the box takes its name from the title beside it, which core leaves unlinked
Behaviour.specify("input[name='_.deploymentsFromProductionStage']", "dora-stage-block-name", 0, function (box) {
  var title = box.nextElementSibling;
  if (title === null || title.tagName !== "LABEL") {
    return;
  }
  if (!title.id) {
    title.id = "dora-deployments-from-stage-title";
  }
  box.setAttribute("aria-labelledby", title.id);
});
