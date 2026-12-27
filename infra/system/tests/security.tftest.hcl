# Runs against a simulated AWS: needs no account and creates nothing.
mock_provider "aws" {
  mock_data "aws_availability_zones" { defaults = { names = ["us-east-1a", "us-east-1b"] } }
  mock_resource "aws_iam_role" { defaults = { arn = "arn:aws:iam::123456789012:role/test" } }
  mock_resource "aws_lb" { defaults = { arn = "arn:aws:elasticloadbalancing:us-east-1:123456789012:loadbalancer/app/foms/1" } }
  mock_resource "aws_lb_target_group" { defaults = { arn = "arn:aws:elasticloadbalancing:us-east-1:123456789012:targetgroup/foms/1" } }
  mock_resource "aws_ecs_task_definition" { defaults = { arn = "arn:aws:ecs:us-east-1:123456789012:task-definition/foms:1" } }
  mock_resource "aws_ssm_parameter" { defaults = { arn = "arn:aws:ssm:us-east-1:123456789012:parameter/foms/test" } }
}

variables {
  my_ip     = "203.0.113.7"
  image_tag = "test"
}

run "only_my_address_can_reach_the_system" {
  assert {
    condition     = aws_vpc_security_group_ingress_rule.me.cidr_ipv4 == "203.0.113.7/32"
    error_message = "The load balancer must accept only the given address."
  }
  assert {
    condition     = alltrue([for rule in aws_vpc_security_group_ingress_rule.internal : rule.cidr_ipv4 == null && rule.referenced_security_group_id != null])
    error_message = "Internal parts must accept connections only from other parts, not from addresses."
  }
}

run "databases_are_private_and_leave_nothing_behind" {
  assert {
    condition     = alltrue([for db in aws_db_instance.this : !db.publicly_accessible && db.storage_encrypted])
    error_message = "Databases must be private and encrypted."
  }
  assert {
    condition     = alltrue([for db in aws_db_instance.this : db.skip_final_snapshot && db.backup_retention_period == 0])
    error_message = "Destroy must not leave snapshots that cost money."
  }
}

run "passwords_are_not_plain_settings" {
  assert {
    condition = alltrue(flatten([for task in aws_ecs_task_definition.this :
    [for setting in jsondecode(task.container_definitions)[0].environment : !strcontains(setting.name, "PASSWORD")]]))
    error_message = "Passwords must come from the parameter store."
  }
}

run "a_range_of_addresses_is_refused" {
  command = plan
  variables { my_ip = "0.0.0.0/0" }
  expect_failures = [var.my_ip]
}
