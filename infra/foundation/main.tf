# Kept apart from the system, so that destroying the system does not remove the budget alert.
terraform {
  required_version = ">= 1.11"
  required_providers {
    aws = { source = "hashicorp/aws", version = "~> 6.0" }
  }
}

variable "region" {
  type    = string
  default = "us-east-1"
}

variable "alert_email" {
  type        = string
  description = "Receives the budget alerts. Set it in terraform.tfvars, which Git ignores."
}

variable "monthly_budget_usd" {
  type    = number
  default = 10
}

provider "aws" {
  region = var.region
}

# Only sends emails. It does not stop anything, and AWS updates costs a few times a day.
resource "aws_budgets_budget" "monthly" {
  name         = "foms-monthly"
  budget_type  = "COST"
  limit_amount = tostring(var.monthly_budget_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  dynamic "notification" {
    for_each = [["ACTUAL", 50], ["ACTUAL", 80], ["ACTUAL", 100], ["FORECASTED", 100]]
    content {
      notification_type          = notification.value[0]
      threshold                  = notification.value[1]
      threshold_type             = "PERCENTAGE"
      comparison_operator        = "GREATER_THAN"
      subscriber_email_addresses = [var.alert_email]
    }
  }
}

resource "aws_ecr_repository" "service" {
  for_each             = toset(["foms", "foms-settlement"])
  name                 = each.key
  image_tag_mutability = "IMMUTABLE" # a tag is a Git commit and always means the same image
  force_delete         = true        # so that destroy also works while images exist
}
